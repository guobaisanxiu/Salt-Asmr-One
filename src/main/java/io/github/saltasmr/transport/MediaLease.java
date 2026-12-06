/*
 * Salt ASMR One - host integration.
 *
 * Ported from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One; see docs/HOST_ABI_REPORT.md for provenance.
 */
package io.github.saltasmr.transport;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * An already-authorized, fixed media resource, never a caller-supplied proxy target.
 *
 * <p>Salt ASMR One identity is the {@code AsmrMedia.key} string, so unlike the reference
 * implementation this lease no longer carries a platform enum, account scope or decoded PCM
 * source. What remains is the security-relevant part: a fixed HTTPS upstream, a whitelist of
 * safe request headers, the expected content length and the expiry instant.</p>
 *
 * <p>Logged-in playback may point at {@code https://api.asmr.one/api/media/stream/...}, which
 * needs a bearer token. Credentials are therefore allowed for exactly that host and nowhere else;
 * CDN hosts never receive them. See {@link #allowsAuthorization(URI)}.</p>
 */
public final class MediaLease {
    /** The only upstream host that may receive {@code Authorization: Bearer ...}. */
    public static final String AUTHORIZATION_HOST = "api.asmr.one";
    /** Longest accepted Authorization value (JWT headers are far smaller). */
    public static final int MAX_AUTHORIZATION_LENGTH = 8192;
    /** Exact bearer shape requested by the API client; no control characters, no CRLF. */
    private static final Pattern BEARER = Pattern.compile("Bearer [A-Za-z0-9._~+/-]+=*");
    /** Only headers that a media edge may legitimately need are forwarded. */
    private static final Set<String> SAFE_HEADERS = Set.of(
            "user-agent", "accept", "accept-language", "referer", "cookie");
    private static final long MAX_CONTENT_LENGTH = 2L * 1024 * 1024 * 1024;

    private final URI upstream;
    private final Map<String, String> headers;
    private final long contentLength;
    private final Instant expiresAt;
    private final String cacheKey;

    /**
     * @param upstream fixed HTTPS media URL
     * @param headers  safe request headers (may be empty); {@code Authorization} only for the
     *                 exact {@link #AUTHORIZATION_HOST}
     * @param contentLength expected length in bytes, or {@code -1} when not known yet
     * @param expiresAt instant after which the lease must not be served
     */
    public MediaLease(URI upstream, Map<String, String> headers, long contentLength, Instant expiresAt) {
        this(upstream, headers, contentLength, expiresAt, null);
    }

    /**
     * @param cacheKey stable audio identity ({@code AsmrMedia.key}) used as the disk cache key;
     *                 {@code null}/blank disables caching for this lease. Signing URLs may rotate,
     *                 the key must not.
     */
    public MediaLease(URI upstream, Map<String, String> headers, long contentLength, Instant expiresAt,
                      String cacheKey) {
        Objects.requireNonNull(upstream, "upstream");
        Objects.requireNonNull(expiresAt, "expiresAt");
        requireTarget(upstream);
        this.upstream = upstream;
        this.headers = Map.copyOf(Objects.requireNonNullElse(headers, Map.of()));
        Objects.requireNonNull(this.headers, "headers");
        for (Map.Entry<String, String> entry : this.headers.entrySet()) {
            String name = Objects.requireNonNull(entry.getKey(), "header name");
            String lower = name.toLowerCase(Locale.ROOT);
            if ("authorization".equals(lower)) {
                if (!allowsAuthorization(upstream) || !safeAuthorization(entry.getValue())) {
                    // Never echo the header value: it may be a live bearer token.
                    throw new IllegalArgumentException("Authorization header not permitted for media target");
                }
            } else if (!SAFE_HEADERS.contains(lower) || !safeHeaderValue(entry.getValue())) {
                throw new IllegalArgumentException("Unsupported upstream header");
            }
        }
        if (this.headers.keySet().stream().map(value -> value.toLowerCase(Locale.ROOT)).distinct().count()
                != this.headers.size()) {
            throw new IllegalArgumentException("Duplicate upstream header");
        }
        if (contentLength != -1 && (contentLength < 1 || contentLength > MAX_CONTENT_LENGTH)) {
            throw new IllegalArgumentException("Invalid media content length");
        }
        this.contentLength = contentLength;
        this.expiresAt = expiresAt;
        String normalizedKey = cacheKey == null ? null : cacheKey.trim();
        if (normalizedKey != null && normalizedKey.isEmpty()) normalizedKey = null;
        if (normalizedKey != null && normalizedKey.length() > 512) {
            throw new IllegalArgumentException("Invalid media cache key");
        }
        this.cacheKey = normalizedKey;
    }

    /** A lease whose length is discovered from the upstream on the first range request. */
    public static MediaLease unknownLength(URI upstream, Map<String, String> headers, Instant expiresAt) {
        return new MediaLease(upstream, headers, -1, expiresAt);
    }

    /** Unknown length with a stable audio cache identity. */
    public static MediaLease unknownLength(URI upstream, Map<String, String> headers, Instant expiresAt,
                                           String cacheKey) {
        return new MediaLease(upstream, headers, -1, expiresAt, cacheKey);
    }

    /**
     * True when this exact upstream may receive the bearer credential: HTTPS and host exactly
     * {@link #AUTHORIZATION_HOST}. Subdomains and CDN hosts are deliberately excluded.
     */
    public static boolean allowsAuthorization(URI upstream) {
        if (upstream == null) return false;
        return "https".equalsIgnoreCase(upstream.getScheme())
                && AUTHORIZATION_HOST.equalsIgnoreCase(upstream.getHost());
    }

    /**
     * Defense in depth for callers that build one header map for a whole work: drops
     * {@code Authorization} when the target host is not allowed. The strict constructor still
     * rejects such a lease when built directly.
     */
    public static Map<String, String> sanitizeHeaders(URI upstream, Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) return Map.of();
        if (allowsAuthorization(upstream)) return Map.copyOf(headers);
        Map<String, String> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && "authorization".equalsIgnoreCase(entry.getKey())) continue;
            sanitized.put(entry.getKey(), entry.getValue());
        }
        return Map.copyOf(sanitized);
    }

    /**
     * Validates that {@code target} is an acceptable media target: HTTPS, no credentials and no
     * fragment. Plain HTTP is never accepted, even for loopback fixture URLs.
     */
    public static void requireTarget(URI target) {
        Objects.requireNonNull(target, "target");
        String host = target.getHost();
        if (host == null || !"https".equalsIgnoreCase(target.getScheme())
                || (target.getPort() != -1 && target.getPort() != 443)
                || target.getRawUserInfo() != null || target.getRawFragment() != null) {
            throw new IllegalArgumentException("Media target outside transport policy");
        }
    }

    /**
     * Same-host HTTPS redirects only; downgrades and cross-host redirects are rejected, therefore
     * an Authorization header can never cross to another host through the replacement redirect.
     */
    public static void requireRedirect(URI from, URI to) {
        requireTarget(from);
        requireTarget(to);
        if (!from.getHost().equalsIgnoreCase(to.getHost())) {
            throw new IllegalArgumentException("Cross-host media redirect rejected");
        }
    }

    static boolean safeHeaderValue(String text) {
        return text != null && !text.isEmpty() && text.length() <= 8192
                && text.chars().allMatch(value -> value >= 32 && value < 127);
    }

    static boolean safeAuthorization(String text) {
        return text != null && text.length() <= MAX_AUTHORIZATION_LENGTH && BEARER.matcher(text).matches();
    }

    public URI upstream() {
        return upstream;
    }

    public Map<String, String> headers() {
        return headers;
    }

    /** Expected length, or {@code -1} when it still has to be discovered. */
    public long contentLength() {
        return contentLength;
    }

    public Instant expiresAt() {
        return expiresAt;
    }

    /** Stable audio identity used as the disk cache key, or {@code null} when caching is off. */
    public String cacheKey() {
        return cacheKey;
    }

    public boolean isExpired(Instant now) {
        return !now.isBefore(expiresAt);
    }

    /** Credentials are intentionally redacted from every log/exception message. */
    @Override
    public String toString() {
        return "MediaLease[https, credentials redacted]";
    }
}
