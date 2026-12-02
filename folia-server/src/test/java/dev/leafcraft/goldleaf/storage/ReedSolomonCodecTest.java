package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 verification suite for {@link ReedSolomonCodec} ({@code goldleaf-ADR-036} §3.7, {@code S-004}).
 */
class ReedSolomonCodecTest {

    @Test
    void raid5RoundTripAndExhaustiveSingleShardLoss() {
        final byte[] payload = randomBytes(131_077, 42L);
        final byte[][] shards = ReedSolomonCodec.encode(payload, 2, 1);
        assertEquals(3, shards.length);

        // Fast path: all data shards present
        final boolean[] allPresent = { true, true, true };
        assertArrayEquals(payload, ReedSolomonCodec.reconstruct(shards, allPresent, 2, 1, payload.length));

        // Exhaustive single-shard loss (data 0, data 1, parity 2)
        for (int missing = 0; missing < 3; missing++) {
            final byte[][] degraded = new byte[3][];
            final boolean[] present = new boolean[3];
            for (int i = 0; i < 3; i++) {
                if (i != missing) {
                    degraded[i] = shards[i].clone();
                    present[i] = true;
                }
            }
            assertArrayEquals(
                payload,
                ReedSolomonCodec.reconstruct(degraded, present, 2, 1, payload.length),
                "RAID-5 (2,1) must reconstruct when shard " + missing + " is lost"
            );
        }
    }

    @Test
    void raid6ExhaustiveDualShardLossAcrossAll15Combinations() {
        final byte[] payload = randomBytes(200_003, 99L);
        final int k = 4;
        final int m = 2;
        final byte[][] shards = ReedSolomonCodec.encode(payload, k, m);
        assertEquals(6, shards.length);

        for (int missA = 0; missA < 6; missA++) {
            for (int missB = missA + 1; missB < 6; missB++) {
                final byte[][] degraded = new byte[6][];
                final boolean[] present = new boolean[6];
                for (int i = 0; i < 6; i++) {
                    if (i != missA && i != missB) {
                        degraded[i] = shards[i].clone();
                        present[i] = true;
                    }
                }
                assertArrayEquals(
                    payload,
                    ReedSolomonCodec.reconstruct(degraded, present, k, m, payload.length),
                    "RAID-6 (4,2) must reconstruct when shards (" + missA + ", " + missB + ") are lost"
                );
            }
        }
    }

    @Test
    void edgeCaseLengthsEmptyAndSingleByte() {
        final byte[] empty = new byte[0];
        final byte[][] emptyShards = ReedSolomonCodec.encode(empty, 4, 2);
        assertArrayEquals(empty, ReedSolomonCodec.reconstruct(
            emptyShards,
            new boolean[]{ false, true, false, true, true, true },
            4,
            2,
            0
        ));

        final byte[] oneByte = new byte[]{ 0x7A };
        final byte[][] oneShards = ReedSolomonCodec.encode(oneByte, 4, 2);
        final byte[][] degraded = new byte[6][];
        degraded[1] = oneShards[1];
        degraded[3] = oneShards[3];
        degraded[4] = oneShards[4];
        degraded[5] = oneShards[5];
        assertArrayEquals(oneByte, ReedSolomonCodec.reconstruct(
            degraded,
            new boolean[]{ false, true, false, true, true, true },
            4,
            2,
            1
        ));
    }

    @Test
    void failClosedOnInsufficientShardsOrInvalidParams() {
        final byte[] payload = randomBytes(1024, 7L);
        final byte[][] shards = ReedSolomonCodec.encode(payload, 4, 2);
        final boolean[] onlyThree = { true, true, true, false, false, false };
        assertThrows(
            IllegalArgumentException.class,
            () -> ReedSolomonCodec.reconstruct(shards, onlyThree, 4, 2, payload.length)
        );
        assertThrows(IllegalArgumentException.class, () -> ReedSolomonCodec.encode(payload, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> ReedSolomonCodec.encode(payload, 17, 1));
        assertThrows(IllegalArgumentException.class, () -> ReedSolomonCodec.encode(payload, 4, 0));
        assertThrows(IllegalArgumentException.class, () -> ReedSolomonCodec.encode(payload, 4, 9));

        final byte[][] mismatched = Arrays.copyOf(shards, shards.length);
        mismatched[0] = new byte[10];
        assertThrows(
            IllegalArgumentException.class,
            () -> ReedSolomonCodec.reconstruct(mismatched, new boolean[]{ true, true, true, true, false, false }, 4, 2, payload.length)
        );
    }

    private static byte[] randomBytes(final int length, final long seed) {
        final byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }
}
