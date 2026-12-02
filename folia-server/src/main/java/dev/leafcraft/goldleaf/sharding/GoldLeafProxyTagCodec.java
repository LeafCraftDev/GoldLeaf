package dev.leafcraft.goldleaf.sharding;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.Nullable;

/**
 * Wire codec and HMAC-SHA256 verifier for the {@code goldleaf:proxy_tag} login plugin channel
 * ({@code goldleaf-ADR-036} A.5, {@code S-004}).
 *
 * <p>Matches {@code QuicksilverProxyTagCodec} byte-for-byte:
 * {@code [uint8 version=1] [UTF proxyId] [UTF localeGroup] [int64 timestampMillis]
 * [byte[16] hmacTag]}.</p>
 */
public final class GoldLeafProxyTagCodec {

    public static final String CHANNEL = "goldleaf:proxy_tag";
    public static final int VERSION = 1;
    public static final int MAX_PROXY_ID_LENGTH = 64;
    public static final int MAX_LOCALE_GROUP_LENGTH = 32;
    public static final int HMAC_TAG_LENGTH = 16;

    private GoldLeafProxyTagCodec() {
    }

    /**
     * Decoded owner-proxy tag payload binding a logging-in player to their ingress proxy and PoP.
     */
    public record ProxyTag(
        int version,
        String proxyId,
        String localeGroup,
        long timestampMillis
    ) {
    }

    /**
     * Encodes a signed {@code goldleaf:proxy_tag} payload for {@code playerId}.
     */
    public static byte[] encode(
        final String proxyId,
        final @Nullable String localeGroup,
        final UUID playerId,
        final long timestampMillis,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(playerId, "playerId");
        final String normalizedProxyId = validateProxyId(proxyId);
        final String normalizedLocale = normalizeLocaleGroup(localeGroup);
        final byte[] hmac = computeHmac(
            VERSION,
            normalizedProxyId,
            normalizedLocale,
            playerId,
            timestampMillis,
            clusterSecret
        );
        final ByteArrayOutputStream out = new ByteArrayOutputStream(96);
        try (DataOutputStream dos = new DataOutputStream(out)) {
            dos.writeByte(VERSION);
            dos.writeUTF(normalizedProxyId);
            dos.writeUTF(normalizedLocale);
            dos.writeLong(timestampMillis);
            dos.write(hmac);
        }
        return out.toByteArray();
    }

    /**
     * Decodes and verifies a {@code goldleaf:proxy_tag} payload fail-closed ({@code S-004}).
     */
    public static ProxyTag decodeAndVerify(
        final byte[] payload,
        final UUID playerId,
        final @Nullable String clusterSecret,
        final long nowMillis,
        final long clockSkewMaxMs
    ) throws IOException {
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(playerId, "playerId");
        if (clockSkewMaxMs <= 0L) {
            throw new IOException("clockSkewMaxMs must be > 0: " + clockSkewMaxMs);
        }
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(payload))) {
            final int version = dis.readUnsignedByte();
            if (version != VERSION) {
                throw new IOException("Unsupported goldleaf:proxy_tag version: " + version);
            }
            final String proxyId = validateProxyId(dis.readUTF());
            final String localeGroup = normalizeLocaleGroup(dis.readUTF());
            final long timestampMillis = dis.readLong();
            final byte[] incomingTag = new byte[HMAC_TAG_LENGTH];
            dis.readFully(incomingTag);
            if (dis.available() != 0) {
                throw new IOException("Trailing bytes in goldleaf:proxy_tag payload: " + dis.available());
            }
            final byte[] expectedTag = computeHmac(
                version,
                proxyId,
                localeGroup,
                playerId,
                timestampMillis,
                clusterSecret
            );
            if (!MessageDigest.isEqual(expectedTag, incomingTag)) {
                throw new IOException("HMAC verification failed for goldleaf:proxy_tag from " + proxyId);
            }
            final long skew = Math.abs(nowMillis - timestampMillis);
            if (skew > clockSkewMaxMs) {
                throw new IOException(
                    "Clock skew exceeded for goldleaf:proxy_tag from " + proxyId + ": "
                        + skew + "ms > " + clockSkewMaxMs + "ms"
                );
            }
            return new ProxyTag(version, proxyId, localeGroup, timestampMillis);
        }
    }

    private static String validateProxyId(final @Nullable String proxyId) throws IOException {
        if (proxyId == null || proxyId.isBlank()) {
            throw new IOException("goldleaf:proxy_tag proxyId must not be blank");
        }
        final String trimmed = proxyId.trim();
        if (trimmed.length() > MAX_PROXY_ID_LENGTH) {
            throw new IOException("goldleaf:proxy_tag proxyId exceeds max length " + MAX_PROXY_ID_LENGTH);
        }
        return trimmed;
    }

    private static String normalizeLocaleGroup(final @Nullable String localeGroup) throws IOException {
        if (localeGroup == null || localeGroup.isBlank()) {
            return "global";
        }
        final String normalized = localeGroup.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() > MAX_LOCALE_GROUP_LENGTH) {
            throw new IOException(
                "goldleaf:proxy_tag localeGroup exceeds max length " + MAX_LOCALE_GROUP_LENGTH);
        }
        return normalized;
    }

    private static byte[] computeHmac(
        final int version,
        final String proxyId,
        final String localeGroup,
        final UUID playerId,
        final long timestampMillis,
        final @Nullable String clusterSecret
    ) throws IOException {
        if (clusterSecret == null || clusterSecret.isEmpty()) {
            return new byte[HMAC_TAG_LENGTH];
        }
        final ByteArrayOutputStream macInput = new ByteArrayOutputStream(96);
        try (DataOutputStream dos = new DataOutputStream(macInput)) {
            dos.writeByte(version);
            dos.writeUTF(proxyId);
            dos.writeUTF(localeGroup);
            dos.writeLong(playerId.getMostSignificantBits());
            dos.writeLong(playerId.getLeastSignificantBits());
            dos.writeLong(timestampMillis);
        }
        try {
            final Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(clusterSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            final byte[] full = mac.doFinal(macInput.toByteArray());
            return Arrays.copyOf(full, HMAC_TAG_LENGTH);
        } catch (final GeneralSecurityException ex) {
            throw new IOException("Failed to compute HMAC-SHA256 for goldleaf:proxy_tag", ex);
        }
    }
}
