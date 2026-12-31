package com.github.serezhka.airplay.server.internal.handler.session;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.PointerByReference;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves CDN hosts without waiting on a slow AAAA answer.
 * <p>
 * Dual-stack {@code getaddrinfo} can sit for seconds when the AAAA query stalls,
 * which delayed the first HLS fragment. An IPv4 lookup returns as soon as the A
 * record is in; IPv6 is used only when no IPv4 address exists.
 */
final class HlsHostResolver {

    private static final long CACHE_TTL_NANOS = 60_000_000_000L;
    private static final ConcurrentHashMap<String, CacheEntry> CACHE = new ConcurrentHashMap<>();

    private HlsHostResolver() {
    }

    static List<InetAddress> resolve(String host) throws UnknownHostException {
        if (host == null || host.isBlank()) {
            throw new UnknownHostException("empty host");
        }
        if (isLiteral(host)) {
            return List.of(InetAddress.getByName(host));
        }
        String key = host.toLowerCase(Locale.ROOT);
        CacheEntry cached = CACHE.get(key);
        long now = System.nanoTime();
        if (cached != null && now - cached.atNanos < CACHE_TTL_NANOS) {
            return cached.addresses;
        }
        List<InetAddress> resolved = nativeLookup(host, NativeLib.familyInet());
        if (resolved.isEmpty()) {
            resolved = nativeLookup(host, NativeLib.familyInet6());
        }
        if (resolved.isEmpty()) {
            resolved = List.of(InetAddress.getAllByName(host));
        }
        CACHE.put(key, new CacheEntry(resolved, now));
        return resolved;
    }

    private static boolean isLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if ((c < '0' || c > '9') && c != '.') {
                return false;
            }
        }
        return host.indexOf('.') >= 0;
    }

    private static List<InetAddress> nativeLookup(String host, int family) {
        NativeLib lib = NativeLib.get();
        if (lib == null) {
            return List.of();
        }
        Structure hints = hints(family, lib.layout);
        PointerByReference result = new PointerByReference();
        int rc;
        try {
            rc = lib.api.getaddrinfo(host, null, hints, result);
        } catch (Throwable t) {
            return List.of();
        }
        if (rc != 0 || result.getValue() == null) {
            return List.of();
        }
        List<InetAddress> addresses = new ArrayList<>();
        try {
            Pointer cursor = result.getValue();
            while (cursor != null) {
                ResolvedInfo info = readInfo(cursor, lib.layout);
                String numeric = numericHost(lib, info);
                if (numeric != null) {
                    try {
                        InetAddress address = InetAddress.getByName(numeric);
                        if (!addresses.contains(address)) {
                            addresses.add(address);
                        }
                    } catch (UnknownHostException ignored) {
                        // Skip a sockaddr we cannot turn into an address.
                    }
                }
                cursor = info.next;
            }
        } finally {
            lib.api.freeaddrinfo(result.getValue());
        }
        return List.copyOf(addresses);
    }

    private static Structure hints(int family, Layout layout) {
        return switch (layout) {
            case LINUX -> {
                LinuxAddrInfo info = new LinuxAddrInfo();
                info.ai_family = family;
                info.ai_socktype = 1;
                info.write();
                yield info;
            }
            case BSD -> {
                BsdAddrInfo info = new BsdAddrInfo();
                info.ai_family = family;
                info.ai_socktype = 1;
                info.write();
                yield info;
            }
            case WINDOWS -> {
                WinAddrInfo info = new WinAddrInfo();
                info.ai_family = family;
                info.ai_socktype = 1;
                info.write();
                yield info;
            }
        };
    }

    private static ResolvedInfo readInfo(Pointer pointer, Layout layout) {
        return switch (layout) {
            case LINUX -> {
                LinuxAddrInfo info = new LinuxAddrInfo(pointer);
                info.read();
                yield new ResolvedInfo(info.ai_addr, info.ai_addrlen, info.ai_next);
            }
            case BSD -> {
                BsdAddrInfo info = new BsdAddrInfo(pointer);
                info.read();
                yield new ResolvedInfo(info.ai_addr, info.ai_addrlen, info.ai_next);
            }
            case WINDOWS -> {
                WinAddrInfo info = new WinAddrInfo(pointer);
                info.read();
                yield new ResolvedInfo(info.ai_addr, (int) info.ai_addrlen, info.ai_next);
            }
        };
    }

    private static String numericHost(NativeLib lib, ResolvedInfo info) {
        if (info.addr == null || info.addrLen <= 0) {
            return null;
        }
        byte[] host = new byte[64];
        int rc = lib.api.getnameinfo(info.addr, info.addrLen, host, host.length, null, 0, lib.numericHostFlag);
        if (rc != 0) {
            return null;
        }
        int end = 0;
        while (end < host.length && host[end] != 0) {
            end++;
        }
        return end == 0 ? null : new String(host, 0, end);
    }

    private record CacheEntry(List<InetAddress> addresses, long atNanos) {
    }

    enum Layout { LINUX, BSD, WINDOWS }

    /** Shared view of a platform {@code addrinfo} after the native list is walked. */
    private static final class ResolvedInfo {
        final Pointer addr;
        final int addrLen;
        final Pointer next;

        ResolvedInfo(Pointer addr, int addrLen, Pointer next) {
            this.addr = addr;
            this.addrLen = addrLen;
            this.next = next;
        }
    }

    public static final class LinuxAddrInfo extends Structure {
        public int ai_flags;
        public int ai_family;
        public int ai_socktype;
        public int ai_protocol;
        public int ai_addrlen;
        public Pointer ai_addr;
        public Pointer ai_canonname;
        public Pointer ai_next;

        public LinuxAddrInfo() {
        }

        public LinuxAddrInfo(Pointer pointer) {
            super(pointer);
        }

        @Override
        protected List<String> getFieldOrder() {
            return List.of("ai_flags", "ai_family", "ai_socktype", "ai_protocol",
                    "ai_addrlen", "ai_addr", "ai_canonname", "ai_next");
        }
    }

    public static final class BsdAddrInfo extends Structure {
        public int ai_flags;
        public int ai_family;
        public int ai_socktype;
        public int ai_protocol;
        public int ai_addrlen;
        public Pointer ai_canonname;
        public Pointer ai_addr;
        public Pointer ai_next;

        public BsdAddrInfo() {
        }

        public BsdAddrInfo(Pointer pointer) {
            super(pointer);
        }

        @Override
        protected List<String> getFieldOrder() {
            return List.of("ai_flags", "ai_family", "ai_socktype", "ai_protocol",
                    "ai_addrlen", "ai_canonname", "ai_addr", "ai_next");
        }
    }

    public static final class WinAddrInfo extends Structure {
        public int ai_flags;
        public int ai_family;
        public int ai_socktype;
        public int ai_protocol;
        public long ai_addrlen;
        public Pointer ai_canonname;
        public Pointer ai_addr;
        public Pointer ai_next;

        public WinAddrInfo() {
        }

        public WinAddrInfo(Pointer pointer) {
            super(pointer);
        }

        @Override
        protected List<String> getFieldOrder() {
            return List.of("ai_flags", "ai_family", "ai_socktype", "ai_protocol",
                    "ai_addrlen", "ai_canonname", "ai_addr", "ai_next");
        }
    }

    private interface CLib extends Library {
        int getaddrinfo(String node, String service, Structure hints, PointerByReference res);

        void freeaddrinfo(Pointer res);

        int getnameinfo(Pointer addr, int addrlen, byte[] host, int hostlen, byte[] serv, int servlen, int flags);
    }

    private interface WinLib extends Library {
        int getaddrinfo(String node, String service, Structure hints, PointerByReference res);

        void freeaddrinfo(Pointer res);

        int getnameinfo(Pointer addr, int addrlen, byte[] host, int hostlen, byte[] serv, int servlen, int flags);

        int WSAStartup(short version, byte[] data);
    }

    private static final class NativeLib {
        private static volatile NativeLib instance;
        private static volatile boolean failed;

        final Layout layout;
        final CLib api;
        /** Linux {@code NI_NUMERICHOST} is 1; macOS and Windows use 2. */
        final int numericHostFlag;

        private NativeLib(Layout layout, CLib api, int numericHostFlag) {
            this.layout = layout;
            this.api = api;
            this.numericHostFlag = numericHostFlag;
        }

        static int familyInet() {
            return 2;
        }

        static int familyInet6() {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (os.contains("mac") || os.contains("darwin")) {
                return 30;
            }
            if (os.contains("win")) {
                return 23;
            }
            return 10;
        }

        static NativeLib get() {
            NativeLib current = instance;
            if (current != null || failed) {
                return current;
            }
            synchronized (NativeLib.class) {
                if (instance != null || failed) {
                    return instance;
                }
                try {
                    instance = load();
                } catch (Throwable t) {
                    failed = true;
                }
                return instance;
            }
        }

        private static NativeLib load() {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            boolean windows = os.contains("win");
            boolean bsd = os.contains("mac") || os.contains("darwin");
            if (windows) {
                WinLib win = Native.load("ws2_32", WinLib.class);
                win.WSAStartup((short) 0x0202, new byte[512]);
                return new NativeLib(Layout.WINDOWS, new CLib() {
                    @Override
                    public int getaddrinfo(String node, String service, Structure hints, PointerByReference res) {
                        return win.getaddrinfo(node, service, hints, res);
                    }

                    @Override
                    public void freeaddrinfo(Pointer res) {
                        win.freeaddrinfo(res);
                    }

                    @Override
                    public int getnameinfo(Pointer addr, int addrlen, byte[] host, int hostlen,
                                           byte[] serv, int servlen, int flags) {
                        return win.getnameinfo(addr, addrlen, host, hostlen, serv, servlen, flags);
                    }
                }, 2);
            }
            CLib libc = Native.load("c", CLib.class);
            return new NativeLib(bsd ? Layout.BSD : Layout.LINUX, libc, bsd ? 2 : 1);
        }
    }
}
