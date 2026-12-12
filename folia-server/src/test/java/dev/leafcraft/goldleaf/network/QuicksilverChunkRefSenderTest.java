package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

final class QuicksilverChunkRefSenderTest {

    private final QuicksilverChunkRefSender sender = new QuicksilverChunkRefSender();

    @AfterEach
    void tearDown() {
        this.sender.resetForTest();
    }

    @Test
    void nonCapablePlayerSkipsChunkRefProtocolCompletely() {
        final UUID vanillaPlayer = UUID.randomUUID();
        final List<byte[]> emitted = new ArrayList<>();
        final long hash = QuicksilverChunkRefSender.computeChunkContentHash(
            "minecraft:overworld", 2, -3, new int[]{1, 0, 4}, 0, 0
        );

        assertFalse(this.sender.trySendOrTag(vanillaPlayer, "minecraft:overworld", 2, -3, hash, emitted::add));
        assertTrue(emitted.isEmpty(), "Non-Quicksilver player must emit zero chunk_ref frames");
        assertEquals(0, this.sender.activeKnownChunkCount());
    }

    @Test
    void firstViewerTagsSubsequentViewersSendDigestRefAndEpochChangeInvalidates() {
        final UUID p1 = UUID.randomUUID();
        final UUID p2 = UUID.randomUUID();
        final UUID p3 = UUID.randomUUID();
        this.sender.markCapable(p1);
        this.sender.markCapable(p2);
        this.sender.markCapable(p3);

        final long hashV1 = QuicksilverChunkRefSender.computeChunkContentHash(
            "minecraft:overworld", 5, -8, new int[]{0, 2, 0}, 1, 0
        );
        final List<byte[]> emitted = new ArrayList<>();

        // Viewer 1 -> OP_CHUNK_TAG + falls through to full chunk packet
        assertFalse(this.sender.trySendOrTag(p1, "minecraft:overworld", 5, -8, hashV1, emitted::add));
        assertEquals(1, emitted.size());
        final var tagFrame = QuicksilverChunkRefSender.decodeChunkFrame(emitted.get(0));
        assertNotNull(tagFrame);
        assertEquals(QuicksilverChunkRefSender.OP_CHUNK_TAG, tagFrame.opcode());
        assertEquals(5, tagFrame.chunkX());
        assertEquals(-8, tagFrame.chunkZ());
        assertEquals(hashV1, tagFrame.contentHash());
        assertEquals("minecraft:overworld", tagFrame.worldId());

        // Viewers 2 & 3 -> OP_CHUNK_REF (returns true, skips full chunk packet)
        assertTrue(this.sender.trySendOrTag(p2, "minecraft:overworld", 5, -8, hashV1, emitted::add));
        assertTrue(this.sender.trySendOrTag(p3, "minecraft:overworld", 5, -8, hashV1, emitted::add));
        assertEquals(3, emitted.size());
        final var refFrame = QuicksilverChunkRefSender.decodeChunkFrame(emitted.get(1));
        assertNotNull(refFrame);
        assertEquals(QuicksilverChunkRefSender.OP_CHUNK_REF, refFrame.opcode());
        assertEquals(hashV1, refFrame.contentHash());
        assertEquals(1L, this.sender.chunkTagsSent());
        assertEquals(2L, this.sender.digestRefsSent());

        // Block/BE mutation bumps sectionEpoch or chunkContentEpoch -> new hash forces fresh OP_CHUNK_TAG
        final long hashV2 = QuicksilverChunkRefSender.computeChunkContentHash(
            "minecraft:overworld", 5, -8, new int[]{0, 3, 0}, 1, 0
        );
        assertNotEquals(hashV1, hashV2);
        assertFalse(this.sender.trySendOrTag(p2, "minecraft:overworld", 5, -8, hashV2, emitted::add));
        assertEquals(QuicksilverChunkRefSender.OP_CHUNK_TAG,
            QuicksilverChunkRefSender.decodeChunkFrame(emitted.get(3)).opcode());
        assertTrue(this.sender.trySendOrTag(p3, "minecraft:overworld", 5, -8, hashV2, emitted::add));
        assertEquals(QuicksilverChunkRefSender.OP_CHUNK_REF,
            QuicksilverChunkRefSender.decodeChunkFrame(emitted.get(4)).opcode());
    }

    @Test
    void chunkMissEvictsEntryAndDropQuitReleasesAllStateS002() {
        final UUID p1 = UUID.randomUUID();
        final UUID p2 = UUID.randomUUID();
        this.sender.markCapable(p1);
        this.sender.markCapable(p2);

        final long hash = QuicksilverChunkRefSender.computeChunkContentHash(
            "minecraft:overworld", 0, 0, new int[]{1}, 0, 0
        );
        final List<byte[]> emitted = new ArrayList<>();

        assertFalse(this.sender.trySendOrTag(p1, "minecraft:overworld", 0, 0, hash, emitted::add));
        assertTrue(this.sender.trySendOrTag(p2, "minecraft:overworld", 0, 0, hash, emitted::add));
        assertEquals(1, this.sender.activeKnownChunkCount());

        // OP_CHUNK_MISS invalidates matching hash so next send re-tags
        this.sender.invalidateKnownChunk("minecraft:overworld", 0, 0, hash);
        assertEquals(0, this.sender.activeKnownChunkCount());
        assertFalse(this.sender.trySendOrTag(p1, "minecraft:overworld", 0, 0, hash, emitted::add));
        assertTrue(this.sender.trySendOrTag(p2, "minecraft:overworld", 0, 0, hash, emitted::add));

        // Dropping chunk for p1 keeps entry alive for p2; quitting p2 frees it cleanly (S-002)
        this.sender.onPlayerDropChunk(p1, "minecraft:overworld", 0, 0);
        assertEquals(1, this.sender.activeKnownChunkCount());
        this.sender.onPlayerQuit(p2);
        assertEquals(0, this.sender.activeKnownChunkCount());
        assertEquals(1, this.sender.capablePlayerCount());
        this.sender.onPlayerQuit(p1);
        assertEquals(0, this.sender.capablePlayerCount());

        // Malformed wire frames fail closed (S-004)
        assertNull(QuicksilverChunkRefSender.decodeChunkFrame(null));
        assertNull(QuicksilverChunkRefSender.decodeChunkFrame(new byte[]{0x01, 0x03}));
        assertNull(QuicksilverChunkRefSender.decodeChunkFrame(new byte[]{0x02, 0x03, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 'a'}));
    }
}
