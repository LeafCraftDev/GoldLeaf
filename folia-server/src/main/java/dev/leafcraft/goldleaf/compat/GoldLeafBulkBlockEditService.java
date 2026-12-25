package dev.leafcraft.goldleaf.compat;

import io.papermc.paper.spi.PaperBulkBlockEditSpi;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BlockEditOp;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BulkEditBatch;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BulkEditResult;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.CuboidFillRequest;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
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

    public record CuboidChunkResult(
        int appliedBlocks,
        int claimDeniedBlocks,
        int sectionsEpochIncremented,
        int relightSectionsQueued
    ) {
    }

    @FunctionalInterface
    public interface CuboidPartitionExecutor {
        CompletableFuture<CuboidChunkResult> executeCuboidPartition(
            RegionKey regionKey,
            @Nullable UUID actorId,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            String blockStateSpec,
            ClaimVerifier claimVerifier,
            boolean triggerRelight,
            boolean notifyClients
        );
    }

    private static final GoldLeafBulkBlockEditService GLOBAL = new GoldLeafBulkBlockEditService();

    /**
     * Thread-local guard set by {@link dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinator}
     * and {@link dev.leafcraft.goldleaf.audit.GoldLeafAuditRollbackCoordinator} so internal
     * rewind/rollback/undo restores do not self-log back into the action audit stream.
     */
    public static final ThreadLocal<Boolean> SUPPRESS_AUDIT_FOR_RESTORE =
        ThreadLocal.withInitial(() -> Boolean.FALSE);

    /**
     * Thread-local propagating {@link BulkEditBatch#actorId()} into {@link RegionPartitionExecutor}
     * implementations without altering the SPI signature.
     */
    public static final ThreadLocal<@Nullable UUID> CURRENT_BATCH_ACTOR = new ThreadLocal<>();

    private final int regionShift;
    private volatile @Nullable RegionPartitionExecutor partitionExecutor;
    private volatile @Nullable CuboidPartitionExecutor cuboidExecutor;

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

    public void setCuboidExecutor(final @Nullable CuboidPartitionExecutor executor) {
        this.cuboidExecutor = executor;
    }

    @Override
    public CompletableFuture<BulkEditResult> submitCuboidFill(
        final CuboidFillRequest request,
        final ClaimVerifier claimVerifier
    ) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(claimVerifier, "claimVerifier");
        final RegionShardFence fence = RegionShardFence.get();
        final int minSecX = (request.minX() >> 4) >> this.regionShift;
        final int maxSecX = (request.maxX() >> 4) >> this.regionShift;
        final int minSecZ = (request.minZ() >> 4) >> this.regionShift;
        final int maxSecZ = (request.maxZ() >> 4) >> this.regionShift;
        final int blocksPerRegionSide = 16 << this.regionShift;

        final CuboidPartitionExecutor executor = this.cuboidExecutor != null
            ? this.cuboidExecutor
            : GoldLeafBulkBlockEditService::defaultInMemoryCuboidExecutor;

        final AtomicInteger appliedTotal = new AtomicInteger();
        final AtomicInteger deniedTotal = new AtomicInteger();
        final AtomicInteger epochsTotal = new AtomicInteger();
        final AtomicInteger relightTotal = new AtomicInteger();
        final List<CompletableFuture<Void>> futures = new ArrayList<>();
        int remoteFenced = 0;
        int regionsTouched = 0;

        for (int sz = minSecZ; sz <= maxSecZ; sz++) {
            final int regMinZ = Math.max(request.minZ(), sz * blocksPerRegionSide);
            final int regMaxZ = Math.min(request.maxZ(), (sz + 1) * blocksPerRegionSide - 1);
            for (int sx = minSecX; sx <= maxSecX; sx++) {
                final int regMinX = Math.max(request.minX(), sx * blocksPerRegionSide);
                final int regMaxX = Math.min(request.maxX(), (sx + 1) * blocksPerRegionSide - 1);
                if (fence != null && fence.isRemoteLeasedSection(null, sx, sz)) {
                    final long fencedVol = (long) (regMaxX - regMinX + 1)
                        * (long) (request.maxY() - request.minY() + 1)
                        * (long) (regMaxZ - regMinZ + 1);
                    remoteFenced += (int) Math.min(Integer.MAX_VALUE - remoteFenced, fencedVol);
                    continue;
                }
                regionsTouched++;
                final RegionKey key = new RegionKey(request.worldName(), sx, sz);
                final CompletableFuture<Void> f = executor.executeCuboidPartition(
                    key,
                    request.actorId(),
                    regMinX,
                    request.minY(),
                    regMinZ,
                    regMaxX,
                    request.maxY(),
                    regMaxZ,
                    request.blockStateSpec(),
                    claimVerifier,
                    request.triggerRelight(),
                    request.notifyClients()
                ).thenAccept(stats -> {
                    appliedTotal.addAndGet(stats.appliedBlocks());
                    deniedTotal.addAndGet(stats.claimDeniedBlocks());
                    epochsTotal.addAndGet(stats.sectionsEpochIncremented());
                    relightTotal.addAndGet(stats.relightSectionsQueued());
                });
                futures.add(f);
            }
        }

        final int finalRemoteFenced = remoteFenced;
        final int finalRegionsTouched = regionsTouched;
        if (futures.isEmpty()) {
            return CompletableFuture.completedFuture(
                new BulkEditResult(0, 0, finalRemoteFenced, 0, 0, 0)
            );
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
            .thenApply(ignored -> new BulkEditResult(
                appliedTotal.get(),
                deniedTotal.get(),
                finalRemoteFenced,
                finalRegionsTouched,
                epochsTotal.get(),
                relightTotal.get()
            ));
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

        final UUID prevActor = CURRENT_BATCH_ACTOR.get();
        CURRENT_BATCH_ACTOR.set(batch.actorId());
        try {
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
        } finally {
            if (prevActor != null) {
                CURRENT_BATCH_ACTOR.set(prevActor);
            } else {
                CURRENT_BATCH_ACTOR.remove();
            }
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

    static CompletableFuture<PartitionExecutionStats> defaultInMemoryPartitionExecutor(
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

    static CompletableFuture<CuboidChunkResult> defaultInMemoryCuboidExecutor(
        final RegionKey regionKey,
        final @Nullable UUID actorId,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final String blockStateSpec,
        final ClaimVerifier claimVerifier,
        final boolean triggerRelight,
        final boolean notifyClients
    ) {
        int applied = 0;
        int denied = 0;
        final Set<SectionKey> touchedSections = new HashSet<>();
        final boolean allowAll = claimVerifier == ClaimVerifier.ALLOW_ALL;
        if (allowAll) {
            final long vol = (long) (maxX - minX + 1) * (long) (maxY - minY + 1) * (long) (maxZ - minZ + 1);
            applied = (int) Math.min(Integer.MAX_VALUE, vol);
            for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
                for (int cy = minY >> 4; cy <= maxY >> 4; cy++) {
                    for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                        touchedSections.add(new SectionKey(cx, cy, cz));
                    }
                }
            }
        } else {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    for (int x = minX; x <= maxX; x++) {
                        if (claimVerifier.canModifyBlock(actorId, regionKey.worldName(), x, y, z)) {
                            applied++;
                            touchedSections.add(new SectionKey(x >> 4, y >> 4, z >> 4));
                        } else {
                            denied++;
                        }
                    }
                }
            }
        }
        final int sections = touchedSections.size();
        return CompletableFuture.completedFuture(new CuboidChunkResult(
            applied,
            denied,
            sections,
            triggerRelight ? sections : 0
        ));
    }
}
