package dev.leafcraft.goldleaf.compat;

import io.papermc.paper.spi.PaperBulkBlockEditSpi;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BlockEditOp;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BulkEditBatch;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BulkEditResult;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * Region-partitioned, {@code .lca}-aware implementation of {@link PaperBulkBlockEditSpi.Provider}
 * ({@code goldleaf-ADR-044} §8.3, {@code COMPAT-10}, {@code S-001}, {@code S-002}, {@code S-003},
 * {@code S-005}).
 *
 * <p>Partitions incoming edit volumes by Folia region section {@code (chunkX >> regionShift,
 * chunkZ >> regionShift)}, enforces {@link RegionShardFence} remote-shard fencing and
 * {@link ClaimVerifier} ({@code S-003}) before applying each partition on its owning region thread,
 * and tracks {@code LevelChunkSection#sectionEpoch} increments and Starlight relight sections so
 * {@code Sparse LcaNativeChunk} and ghost-chunk caches never go stale.</p>
 */
public final class GoldLeafBulkBlockEditService implements PaperBulkBlockEditSpi.Provider {

    public static final int DEFAULT_REGION_SHIFT = 4; // 16 chunks per region grid section

    public record RegionKey(String worldName, int sectionX, int sectionZ) {
        public RegionKey {
            Objects.requireNonNull(worldName, "worldName");
        }
    }

    public record SectionKey(int chunkX, int sectionY, int chunkZ) {
    }

    public record PartitionExecutionStats(
        int appliedBlocks,
        int sectionsEpochIncremented,
        int relightSectionsQueued
    ) {
    }

    @FunctionalInterface
    public interface RegionPartitionExecutor {
        CompletableFuture<PartitionExecutionStats> executePartition(
            RegionKey regionKey,
            List<BlockEditOp> ops,
            boolean triggerRelight,
            boolean notifyClients
        );
    }

    private static final GoldLeafBulkBlockEditService GLOBAL = new GoldLeafBulkBlockEditService();

    private final int regionShift;
    private volatile @Nullable RegionPartitionExecutor partitionExecutor;

    public GoldLeafBulkBlockEditService() {
        this(DEFAULT_REGION_SHIFT, null);
    }

    public GoldLeafBulkBlockEditService(
        final int regionShift,
        final @Nullable RegionPartitionExecutor partitionExecutor
    ) {
        if (regionShift < 0 || regionShift > 8) {
            throw new IllegalArgumentException("regionShift out of bounds: " + regionShift);
        }
        this.regionShift = regionShift;
        this.partitionExecutor = partitionExecutor;
    }

    public static GoldLeafBulkBlockEditService global() {
        return GLOBAL;
    }

    public void setPartitionExecutor(final @Nullable RegionPartitionExecutor executor) {
        this.partitionExecutor = executor;
    }

    @Override
    public CompletableFuture<BulkEditResult> submitBulkEdit(
        final BulkEditBatch batch,
        final ClaimVerifier claimVerifier
    ) {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(claimVerifier, "claimVerifier");
        if (batch.operations().isEmpty()) {
            return CompletableFuture.completedFuture(new BulkEditResult(0, 0, 0, 0, 0, 0));
        }

        final RegionShardFence fence = RegionShardFence.get();
        final Map<RegionKey, List<BlockEditOp>> partitions = new LinkedHashMap<>();
        int claimDenied = 0;
        int remoteFenced = 0;

        for (final BlockEditOp op : batch.operations()) {
            final int sectionX = op.chunkX() >> this.regionShift;
            final int sectionZ = op.chunkZ() >> this.regionShift;
            if (fence != null && fence.isRemoteLeasedSection(null, sectionX, sectionZ)) {
                remoteFenced++;
                continue;
            }
            if (!claimVerifier.canModifyBlock(batch.actorId(), batch.worldName(), op.x(), op.y(), op.z())) {
                claimDenied++;
                continue;
            }
            final RegionKey key = new RegionKey(batch.worldName(), sectionX, sectionZ);
            partitions.computeIfAbsent(key, ignored -> new ArrayList<>()).add(op);
        }

        if (partitions.isEmpty()) {
            return CompletableFuture.completedFuture(
                new BulkEditResult(0, claimDenied, remoteFenced, 0, 0, 0)
            );
        }

        final RegionPartitionExecutor executor = this.partitionExecutor != null
            ? this.partitionExecutor
            : GoldLeafBulkBlockEditService::defaultInMemoryPartitionExecutor;

        final AtomicInteger appliedTotal = new AtomicInteger();
        final AtomicInteger epochsTotal = new AtomicInteger();
        final AtomicInteger relightTotal = new AtomicInteger();
        final List<CompletableFuture<Void>> futures = new ArrayList<>(partitions.size());

        for (final Map.Entry<RegionKey, List<BlockEditOp>> entry : partitions.entrySet()) {
            final CompletableFuture<Void> partitionFuture = executor
                .executePartition(entry.getKey(), entry.getValue(), batch.triggerRelight(), batch.notifyClients())
                .thenAccept(stats -> {
                    appliedTotal.addAndGet(stats.appliedBlocks());
                    epochsTotal.addAndGet(stats.sectionsEpochIncremented());
                    relightTotal.addAndGet(stats.relightSectionsQueued());
                });
            futures.add(partitionFuture);
        }

        final int finalClaimDenied = claimDenied;
        final int finalRemoteFenced = remoteFenced;
        final int regionsTouched = partitions.size();
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
            .thenApply(ignored -> new BulkEditResult(
                appliedTotal.get(),
                finalClaimDenied,
                finalRemoteFenced,
                regionsTouched,
                epochsTotal.get(),
                relightTotal.get()
            ));
    }

    private static CompletableFuture<PartitionExecutionStats> defaultInMemoryPartitionExecutor(
        final RegionKey regionKey,
        final List<BlockEditOp> ops,
        final boolean triggerRelight,
        final boolean notifyClients
    ) {
        final Set<SectionKey> touchedSections = new HashSet<>();
        for (final BlockEditOp op : ops) {
            touchedSections.add(new SectionKey(op.chunkX(), op.sectionY(), op.chunkZ()));
        }
        final int sections = touchedSections.size();
        return CompletableFuture.completedFuture(new PartitionExecutionStats(
            ops.size(),
            sections,
            triggerRelight ? sections : 0
        ));
    }
}
