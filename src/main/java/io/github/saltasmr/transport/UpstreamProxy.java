/*
 * Salt ASMR One - host integration.
 *
 * New in Salt ASMR One (not present in Salt Extend Online): the reference
 * PinnedHttpsConnection always used Proxy.NO_PROXY, which breaks networks where ASMR.ONE and its
 * CDN are only reachable through a local HTTP proxy. See docs/HOST_ABI_REPORT.md.
 */
package io.github.saltasmr.transport;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.util.List;
import java.util.Locale;

/**
 * Chooses the proxy used by the loopback transport when it fetches a validated HTTPS upstream.
 *
 * <p>The Salt native player talks to the loopback server, so this plugin's transport - not Salt's
 * player - performs the outbound CDN request and therefore needs its own proxy policy. The policy
 * is injected by the plugin (DIRECT / JDK system proxy / explicit HTTP host:port).</p>
 */
@FunctionalInterface
public interface UpstreamProxy {
    /** Java system property holding {@code direct}, {@code system} or {@code http host:port}. */
    String MODE_PROPERTY = "saltasmr.proxy.mode";
    /** Java system property holding the explicit proxy port for {@code http} mode. */
    String HOST_PROPERTY = "saltasmr.proxy.host";
    /** Java system property holding the explicit proxy port for {@code http} mode. */
    String PORT_PROPERTY = "saltasmr.proxy.port";

    UpstreamProxy DIRECT = uri -> Proxy.NO_PROXY;

    /** Proxy for a validated media target; never null. */
    Proxy proxyFor(URI target);

    /** JDK default {@link ProxySelector} (honours {@code java.net.useSystemProxies}). */
    static UpstreamProxy system() {
        return target -> {
            try {
                ProxySelector selector = ProxySelector.getDefault();
                if (selector == null) return Proxy.NO_PROXY;
                List<Proxy> proxies = selector.select(target);
                if (proxies == null || proxies.isEmpty()) return Proxy.NO_PROXY;
                Proxy proxy = proxies.get(0);
                return proxy == null ? Proxy.NO_PROXY : proxy;
            } catch (RuntimeException failure) {
                return Proxy.NO_PROXY;
            }
        };
    }

    /** Explicit HTTP proxy; HTTPS targets are then tunnelled with CONNECT by the JDK. */
    static UpstreamProxy http(String host, int port) {
        if (host == null || host.isBlank() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid upstream proxy address");
        }
        InetSocketAddress address = InetSocketAddress.createUnresolved(host.trim(), port);
        return target -> new Proxy(Proxy.Type.HTTP, address);
    }

    /** Parses {@code host:port}. */
    static UpstreamProxy http(String hostPort) {
        if (hostPort == null) throw new IllegalArgumentException("Missing upstream proxy address");
        String text = hostPort.trim();
        int colon = text.lastIndexOf(':');
        if (colon <= 0 || colon == text.length() - 1) {
            throw new IllegalArgumentException("Expected upstream proxy in host:port form");
        }
        return http(text.substring(0, colon), Integer.parseInt(text.substring(colon + 1)));
    }

    /**
     * Resolves the plugin default without changing the frozen {@code HostPlayback.open} signature.
     *
     * <p>Order: {@code saltasmr.proxy.mode} (direct/system/http), then the standard
     * {@code http(s).proxyHost/proxyPort} system properties, then the JDK system proxy selector.
     * The plugin is expected to pass its own setting to the three-argument overload; this fallback
     * keeps the two-argument entry point usable and proxy-aware.</p>
     */
    static UpstreamProxy fromSystemProperties() {
        String mode = System.getProperty(MODE_PROPERTY);
        if (mode != null && !mode.isBlank()) {
            switch (mode.trim().toLowerCase(Locale.ROOT)) {
                case "direct":
                    return DIRECT;
                case "system":
                    return system();
                case "http": {
                    String host = System.getProperty(HOST_PROPERTY);
                    int port = parsePort(System.getProperty(PORT_PROPERTY));
                    return http(host, port);
                }
                default:
                    throw new IllegalArgumentException("Unsupported proxy mode");
            }
        }
        String host = System.getProperty("https.proxyHost", System.getProperty("http.proxyHost"));
        if (host != null && !host.isBlank()) {
            int port = parsePort(System.getProperty("https.proxyPort",
                    System.getProperty("http.proxyPort", "8080")));
            try {
                return http(host, port);
            } catch (IllegalArgumentException ignored) {
                // Fall back to the selector below.
            }
        }
        return system();
    }

    private static int parsePort(String value) {
        try {
            return Integer.parseInt(value == null ? "" : value.trim());
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("Invalid upstream proxy port");
        }
    }
}
