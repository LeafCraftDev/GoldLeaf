package dev.leafcraft.goldleaf.network;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

/**
 * Off-tick deferred chunk section snapshot capture, wire encoding, and lease release helper
 * extracted from {@link ClientboundLevelChunkPacketData} ({@code goldleaf-ADR-031}).
 */
public final class DeferredChunkSectionCodec {

    private DeferredChunkSectionCodec() {
    }

    public static ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] captureSections(final LevelChunk levelChunk) {
        final LevelChunkSection[] sections = levelChunk.getSections();
        final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snapshots =
            new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[sections.length];
        for (int i = 0; i < sections.length; i++) {
            final LevelChunkSection section = sections[i];
            final PalettedContainer<BlockState> states = section.getStates();
            final ColdSectionBackingSpi<BlockState> cold = states.paper$getColdBacking();
            final ColdSectionBackingSpi<BlockState> coldSnap = cold != null ? cold.snapshotCopy() : null;
            final PalettedContainer<BlockState> hotSnap = coldSnap == null ? states.copy() : null;
            snapshots[i] = new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
                section.goldleaf$getNonEmptyBlockCount(),
                section.goldleaf$getFluidCount(),
                coldSnap,
                coldSnap != null ? states.strategy.globalMap() : null,
                hotSnap,
                section.getBiomes().copy()
            );
        }
        return snapshots;
    }

    public static byte[] encodeSections(final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snapshots) {
        int totalSize = 0;
        for (final ClientboundLevelChunkPacketData.SectionEncodeSnapshot snap : snapshots) {
            totalSize += snap.serializedSize();
        }
        final byte[] encoded = new byte[totalSize];
        final ByteBuf rawBuf = Unpooled.wrappedBuffer(encoded);
        rawBuf.writerIndex(0);
        final FriendlyByteBuf friendly = new FriendlyByteBuf(rawBuf);
        for (int i = 0; i < snapshots.length; i++) {
            snapshots[i].writeTo(friendly, i);
        }
        if (friendly.writerIndex() != friendly.capacity()) {
            throw new IllegalStateException(
                "Didn't fill deferred chunk buffer: expected " + friendly.capacity() + " bytes, got " + friendly.writerIndex()
            );
        }
        return encoded;
    }

    public static void releaseAll(final ClientboundLevelChunkPacketData.SectionEncodeSnapshot @Nullable [] snapshots) {
        if (snapshots == null) {
            return;
        }
        for (final ClientboundLevelChunkPacketData.SectionEncodeSnapshot snap : snapshots) {
            if (snap != null) {
                snap.release();
            }
        }
    }
}
