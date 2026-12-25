package io.papermc.paper.spi;

import java.util.ArrayList;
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
 * <p>Provides safe, high-throughput region-partitioned block edits and cuboid fills without
 * bypassing {@code LevelChunkSection#sectionEpoch}, Starlight relighting, {@code S-003} protection
 * claims, or {@code RegionShardFence} remote-shard ownership.</p>
 */
public final class PaperBulkBlockEditSpi {

    /**
     * Single block-mutation request targeting world coordinate {@code (x, y, z)}.
     *
     * @param x              block X coordinate
     * @param y              block Y coordinate
     * @param z              block Z coordinate
     * @param blockStateSpec canonical block-state string (e.g. {@code "minecraft:stone"})
     */
    public record BlockEditOp(
        int x,
        int y,
        int z,
        String blockStateSpec
    ) {
        /**
         * Validates that {@code blockStateSpec} is non-null and non-blank.
         *
         * @param x              block X coordinate
         * @param y              block Y coordinate
         * @param z              block Z coordinate
         * @param blockStateSpec canonical block-state string
         * @throws IllegalArgumentException if {@code blockStateSpec} is blank
         */
        public BlockEditOp {
            Objects.requireNonNull(blockStateSpec, "blockStateSpec");
            if (blockStateSpec.isBlank()) {
                throw new IllegalArgumentException("blockStateSpec must not be blank");
            }
        }

        /**
         * Returns the chunk X coordinate containing this block.
         *
         * @return chunk X coordinate ({@code x >> 4})
         */
        public int chunkX() {
            return this.x >> 4;
        }

        /**
         * Returns the chunk Z coordinate containing this block.
         *
         * @return chunk Z coordinate ({@code z >> 4})
         */
        public int chunkZ() {
            return this.z >> 4;
        }

        /**
         * Returns the section Y index containing this block.
         *
         * @return section Y index ({@code y >> 4})
         */
        public int sectionY() {
            return this.y >> 4;
        }
    }

    /**
     * Batch of discrete block edits targeting a single world.
     *
     * @param worldName      world name or canonical dimension identifier
     * @param actorId        optional initiating actor UUID for claim verification
     * @param operations     block mutations to apply
     * @param triggerRelight whether to schedule Starlight relighting for touched chunks
     * @param notifyClients  whether to broadcast chunk/section updates to nearby players
     */
    public record BulkEditBatch(
        String worldName,
        @Nullable UUID actorId,
        List<BlockEditOp> operations,
        boolean triggerRelight,
        boolean notifyClients
    ) {
        /**
         * Validates the world name and freezes the operation list.
         *
         * @param worldName      world name or canonical dimension identifier
         * @param actorId        optional initiating actor UUID
         * @param operations     block mutations to apply
         * @param triggerRelight whether to schedule Starlight relighting
         * @param notifyClients  whether to broadcast chunk updates to nearby players
         * @throws IllegalArgumentException if {@code worldName} is blank
         */
        public BulkEditBatch {
            Objects.requireNonNull(worldName, "worldName");
            if (worldName.isBlank()) {
                throw new IllegalArgumentException("worldName must not be blank");
            }
            operations = List.copyOf(operations);
        }
    }

    /**
     * Axis-aligned cuboid fill request targeting a uniform block state across
     * {@code [minX..maxX] x [minY..maxY] x [minZ..maxZ]}.
     *
     * @param worldName      world name or canonical dimension identifier
     * @param actorId        optional initiating actor UUID for claim verification
     * @param minX           inclusive minimum block X (normalized if greater than {@code maxX})
     * @param minY           inclusive minimum block Y (normalized if greater than {@code maxY})
     * @param minZ           inclusive minimum block Z (normalized if greater than {@code maxZ})
     * @param maxX           inclusive maximum block X (normalized if less than {@code minX})
     * @param maxY           inclusive maximum block Y (normalized if less than {@code minY})
     * @param maxZ           inclusive maximum block Z (normalized if less than {@code minZ})
     * @param blockStateSpec canonical block-state string to fill
     * @param triggerRelight whether to schedule Starlight relighting for touched chunks
     * @param notifyClients  whether to broadcast chunk/section updates to nearby players
     */
    public record CuboidFillRequest(
        String worldName,
        @Nullable UUID actorId,
        int minX,
        int minY,
        int minZ,
        int maxX,
        int maxY,
        int maxZ,
        String blockStateSpec,
        boolean triggerRelight,
        boolean notifyClients
    ) {
        /**
         * Validates the world name and block-state spec and normalizes reversed axis bounds.
         *
         * @param worldName      world name or canonical dimension identifier
         * @param actorId        optional initiating actor UUID
         * @param minX           minimum or first corner block X
         * @param minY           minimum or first corner block Y
         * @param minZ           minimum or first corner block Z
         * @param maxX           maximum or second corner block X
         * @param maxY           maximum or second corner block Y
         * @param maxZ           maximum or second corner block Z
         * @param blockStateSpec canonical block-state string
         * @param triggerRelight whether to schedule Starlight relighting
         * @param notifyClients  whether to broadcast chunk updates to nearby players
         * @throws IllegalArgumentException if {@code worldName} or {@code blockStateSpec} is blank
         */
        public CuboidFillRequest {
            Objects.requireNonNull(worldName, "worldName");
            if (worldName.isBlank()) {
                throw new IllegalArgumentException("worldName must not be blank");
            }
            Objects.requireNonNull(blockStateSpec, "blockStateSpec");
            if (blockStateSpec.isBlank()) {
                throw new IllegalArgumentException("blockStateSpec must not be blank");
            }
            if (minX > maxX) {
                final int tmp = minX;
                minX = maxX;
                maxX = tmp;
            }
            if (minY > maxY) {
                final int tmp = minY;
                minY = maxY;
                maxY = tmp;
            }
            if (minZ > maxZ) {
                final int tmp = minZ;
                minZ = maxZ;
                maxZ = tmp;
            }
        }

        /**
         * Returns the total number of blocks covered by this cuboid.
         *
         * @return total block volume
         */
        public long volume() {
            return (long) (this.maxX - this.minX + 1)
                * (long) (this.maxY - this.minY + 1)
                * (long) (this.maxZ - this.minZ + 1);
        }
    }

    /**
     * Aggregate summary of a completed bulk block edit or cuboid fill.
     *
     * @param appliedBlocks            number of blocks mutated
     * @param claimDeniedBlocks        number of blocks denied by the {@link ClaimVerifier}
     * @param remoteFencedBlocks       number of blocks skipped due to remote shard ownership
     * @param regionsTouched           number of distinct Folia regions touched
     * @param sectionsEpochIncremented number of chunk sections whose {@code sectionEpoch} incremented
     * @param relightSectionsQueued    number of chunk sections queued for Starlight relighting
     */
    public record BulkEditResult(
        int appliedBlocks,
        int claimDeniedBlocks,
        int remoteFencedBlocks,
        int regionsTouched,
        int sectionsEpochIncremented,
        int relightSectionsQueued
    ) {
    }

    /**
     * Optional claim / protection hook invoked per block before applying mutations ({@code S-003}).
     */
    @FunctionalInterface
    public interface ClaimVerifier {

        /**
         * Permissive verifier allowing edits at every coordinate.
         */
        ClaimVerifier ALLOW_ALL = (actorId, worldName, x, y, z) -> true;

        /**
         * Tests whether {@code actorId} is allowed to modify the block at {@code (worldName, x, y, z)}.
         *
         * @param actorId   optional initiating actor UUID
         * @param worldName world name or canonical dimension identifier
         * @param x         block X coordinate
         * @param y         block Y coordinate
         * @param z         block Z coordinate
         * @return {@code true} if the edit may proceed
         */
        boolean canModifyBlock(@Nullable UUID actorId, String worldName, int x, int y, int z);
    }

    /**
     * Layer 2 backend implementation of {@link PaperBulkBlockEditSpi}.
     */
    public interface Provider {

        /**
         * Submits a batch of discrete block edits partitioned across owning Folia regions.
         *
         * @param batch         edit batch metadata and operations
         * @param claimVerifier protection claim verifier ({@code S-003})
         * @return future completing with aggregate edit statistics
         */
        CompletableFuture<BulkEditResult> submitBulkEdit(BulkEditBatch batch, ClaimVerifier claimVerifier);

        /**
         * Submits a uniform axis-aligned cuboid fill. Providers may execute this directly per
         * chunk section without allocating per-block {@link BlockEditOp} instances.
         *
         * @param request       cuboid fill bounds, block-state spec, and flags
         * @param claimVerifier protection claim verifier ({@code S-003})
         * @return future completing with aggregate edit statistics
         */
        default CompletableFuture<BulkEditResult> submitCuboidFill(
            final CuboidFillRequest request,
            final ClaimVerifier claimVerifier
        ) {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(claimVerifier, "claimVerifier");
            final long volume = request.volume();
            if (volume > 1_000_000L) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "Cuboid fill exceeds fallback expansion limit (" + volume + "); register a native Provider"
                ));
            }
            final List<BlockEditOp> ops = new ArrayList<>((int) volume);
            for (int y = request.minY(); y <= request.maxY(); y++) {
                for (int z = request.minZ(); z <= request.maxZ(); z++) {
                    for (int x = request.minX(); x <= request.maxX(); x++) {
                        ops.add(new BlockEditOp(x, y, z, request.blockStateSpec()));
                    }
                }
            }
            return this.submitBulkEdit(
                new BulkEditBatch(
                    request.worldName(),
                    request.actorId(),
                    ops,
                    request.triggerRelight(),
                    request.notifyClients()
                ),
                claimVerifier
            );
        }
    }

    private static volatile @Nullable Provider provider;

    private PaperBulkBlockEditSpi() {
    }

    /**
     * Registers the active Layer 2 provider, or clears it when {@code impl} is {@code null}.
     *
     * @param impl provider implementation to bind, or {@code null} to clear
     */
    public static void register(final @Nullable Provider impl) {
        provider = impl;
    }

    /**
     * Returns the currently registered provider, or {@code null} if none is active.
     *
     * @return active provider or {@code null}
     */
    public static @Nullable Provider get() {
        return provider;
    }

    /**
     * Returns whether a Layer 2 provider is currently registered.
     *
     * @return {@code true} if a provider is active
     */
    public static boolean isRegistered() {
        return provider != null;
    }

    /**
     * Clears the currently registered provider.
     */
    public static void resetDefault() {
        provider = null;
    }

    /**
     * Submits a batch of discrete block edits partitioned across owning Folia regions.
     *
     * @param batch         edit batch metadata and operations
     * @param claimVerifier protection claim verifier ({@code S-003})
     * @return future completing with aggregate edit statistics, or failed with
     *         {@link UnsupportedOperationException} if no provider is registered
     */
    public static CompletableFuture<BulkEditResult> submitBulkEdit(
        final BulkEditBatch batch,
        final ClaimVerifier claimVerifier
    ) {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(claimVerifier, "claimVerifier");
        final Provider active = provider;
        if (active == null) {
            return CompletableFuture.failedFuture(
                new UnsupportedOperationException("No PaperBulkBlockEditSpi provider registered")
            );
        }
        return active.submitBulkEdit(batch, claimVerifier);
    }

    /**
     * Submits a uniform axis-aligned cuboid fill partitioned across owning Folia regions.
     *
     * @param request       cuboid fill bounds, block-state spec, and flags
     * @param claimVerifier protection claim verifier ({@code S-003})
     * @return future completing with aggregate edit statistics, or failed with
     *         {@link UnsupportedOperationException} if no provider is registered
     */
    public static CompletableFuture<BulkEditResult> submitCuboidFill(
        final CuboidFillRequest request,
        final ClaimVerifier claimVerifier
    ) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(claimVerifier, "claimVerifier");
        final Provider active = provider;
        if (active == null) {
            return CompletableFuture.failedFuture(
                new UnsupportedOperationException("No PaperBulkBlockEditSpi provider registered")
            );
        }
        return active.submitCuboidFill(request, claimVerifier);
    }
}
