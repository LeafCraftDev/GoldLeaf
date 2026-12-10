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
        final ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi desc = levelChunk.paper$getSparseDescriptor();
        final int count = levelChunk.paper$getSectionCountRaw();
        final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snapshots =
            new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[count];
        final net.minecraft.world.level.chunk.PalettedContainerFactory factory =
            desc != null ? levelChunk.getLevel().palettedContainerFactory() : null;
        for (int i = 0; i < count; i++) {
            final LevelChunkSection section = levelChunk.paper$getSectionIfMaterialized(i);
            if (section != null) {
                final ColdSectionBackingSpi<BlockState> directCold = section.paper$getDirectBacking();
                final ColdSectionBackingSpi<BlockState> coldSnap = directCold != null ? directCold.snapshotCopy() : null;
                final BlockState uniformState = (coldSnap == null && !section.paper$hasMaterializedStates())
                    ? section.paper$getUniformState()
                    : null;
                final PalettedContainer<BlockState> hotSnap = (coldSnap == null && uniformState == null)
                    ? section.getStates().copy()
                    : null;
                snapshots[i] = new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
                    section.goldleaf$getNonEmptyBlockCount(),
                    section.goldleaf$getFluidCount(),
                    coldSnap,
                    coldSnap != null || uniformState != null ? net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY : null,
                    hotSnap,
                    section.getBiomes().copy(),
                    uniformState
                );
            } else if (desc != null) {
                final ColdSectionBackingSpi<BlockState> cold = desc.getDirectBacking(i);
                final ColdSectionBackingSpi<BlockState> coldSnap = cold != null ? cold.snapshotCopy() : null;
                final BlockState uniformState = coldSnap == null ? desc.getUniformState(i) : null;
                snapshots[i] = new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
                    desc.getNonEmptyBlockCount(i),
                    desc.getFluidCount(i),
                    coldSnap,
                    net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY,
                    null,
                    desc.createBiomeContainer(i, factory),
                    uniformState
                );
            } else {
                final LevelChunkSection fallback = levelChunk.getSection(i);
                final PalettedContainer<BlockState> states = fallback.getStates();
                final ColdSectionBackingSpi<BlockState> cold = states.paper$getColdBacking();
                final ColdSectionBackingSpi<BlockState> coldSnap = cold != null ? cold.snapshotCopy() : null;
                final PalettedContainer<BlockState> hotSnap = coldSnap == null ? states.copy() : null;
                snapshots[i] = new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
                    fallback.goldleaf$getNonEmptyBlockCount(),
                    fallback.goldleaf$getFluidCount(),
                    coldSnap,
                    coldSnap != null ? states.strategy.globalMap() : null,
                    hotSnap,
                    fallback.getBiomes().copy(),
                    null
                );
            }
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
