package io.papermc.paper.spi;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate region-partitioned, {@code .lca}-aware bulk block-edit SPI
 * ({@code goldleaf-ADR-044} §8.3, {@code COMPAT-10}, {@code S-001}, {@code S-002}, {@code S-003},
 * {@code S-005}).
 *
 * <p>Provides safe, high-throughput region-partitioned block edits for tools such as standard
 * {@code WorldEdit} without bypassing {@code LevelChunkSection#sectionEpoch}, Starlight relighting,
 * {@code S-003} protection claims, or {@code RegionShardFence} remote-shard ownership.</p>
 */
public final class PaperBulkBlockEditSpi {

    public record BlockEditOp(
        int x,
        int y,
        int z,
        String blockStateSpec
    ) {
        public BlockEditOp {
            Objects.requireNonNull(blockStateSpec, "blockStateSpec");
            if (blockStateSpec.isBlank()) {
                throw new IllegalArgumentException("blockStateSpec must not be blank");
            }
        }

        public int chunkX() {
            return this.x >> 4;
        }

        public int chunkZ() {
            return this.z >> 4;
        }

        public int sectionY() {
            return this.y >> 4;
        }
    }

    public record BulkEditBatch(
        String worldName,
        @Nullable UUID actorId,
        List<BlockEditOp> operations,
        boolean triggerRelight,
        boolean notifyClients
    ) {
        public BulkEditBatch {
            Objects.requireNonNull(worldName, "worldName");
            if (worldName.isBlank()) {
                throw new IllegalArgumentException("worldName must not be blank");
            }
            operations = List.copyOf(operations);
        }
    }

    public record BulkEditResult(
        int appliedBlocks,
        int claimDeniedBlocks,
        int remoteFencedBlocks,
        int regionsTouched,
        int sectionsEpochIncremented,
        int relightSectionsQueued
    ) {
    }

    @FunctionalInterface
    public interface ClaimVerifier {
        ClaimVerifier ALLOW_ALL = (actorId, worldName, x, y, z) -> true;

        boolean canModifyBlock(@Nullable UUID actorId, String worldName, int x, int y, int z);
    }

    public interface Provider {
        CompletableFuture<BulkEditResult> submitBulkEdit(BulkEditBatch batch, ClaimVerifier claimVerifier);
    }

    private static volatile @Nullable Provider provider;

    private PaperBulkBlockEditSpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = null;
    }

    public static CompletableFuture<BulkEditResult> submitBulkEdit(
        final BulkEditBatch batch,
        final ClaimVerifier claimVerifier
    ) {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(claimVerifier, "claimVerifier");
        final Provider p = provider;
        if (p == null) {
            return CompletableFuture.failedFuture(
                new UnsupportedOperationException("No PaperBulkBlockEditSpi provider registered")
            );
        }
        return p.submitBulkEdit(batch, claimVerifier);
    }
}
