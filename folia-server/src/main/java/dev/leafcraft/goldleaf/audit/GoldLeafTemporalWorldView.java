package dev.leafcraft.goldleaf.audit;

import dev.leafcraft.goldleaf.storage.GoldLeafPitrService;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.EpochSnapshot;
import io.papermc.paper.history.WorldHistoryService;
import io.papermc.paper.history.WorldHistoryService.ResolutionPolicy;
import io.papermc.paper.history.WorldHistoryService.TemporalEntityStatus;
import io.papermc.paper.history.WorldHistoryService.TemporalWorldView;
import io.papermc.paper.history.WorldHistoryService.ViewProvenance;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import io.papermc.paper.spi.PaperCompatStatusSpi.TimestampedEntityStatus;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Time-pinned, read-only {@link TemporalWorldView} implementation backed by a reference-counted
 * {@link GoldLeafPitrService} epoch pin, a single-slot sequential chunk cursor (zero LRU cache per
 * {@code Rule D-011}), optional {@code goldleaf-ADR-055} sub-epoch audit replay, and strict
 * {@code S-005} tick-thread I/O enforcement.
 *
 * @governedBy goldleaf-ADR-044, goldleaf-ADR-054, goldleaf-ADR-055
 * @trace REQ-GL-STOR-010, REQ-GL-STOR-011, S-002, S-004, S-005
 */
final class GoldLeafTemporalWorldView implements TemporalWorldView {

    private final String worldId;
    private final ViewProvenance provenance;
    private final int layerMask;
    private final ResolutionPolicy policy;
    private final int minSectionY;
    private final @Nullable EpochSnapshot pinnedSnapshot;
    private final GoldLeafPitrService pitrService;
    private final GoldLeafAuditService auditService;
    private final Supplier<PaperCompatStatusSpi.@Nullable Provider> statusProviderSupplier;
    private final BooleanSupplier tickThreadDetector;
    private final IntFunction<String> stateSpecDecoder;
    private final boolean replayAuditActions;
    private final long targetTick;
    private final long targetWallTimeMillis;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    // Single-slot sequential cursor (O(1) memory, zero LRU eviction/thrash loop per Rule D-011).
    private final Object cursorLock = new Object();
    private boolean hasCursorChunk = false;
    private int cursorChunkX = 0;
    private int cursorChunkZ = 0;
    private int @Nullable [][] cursorSections = null;

    GoldLeafTemporalWorldView(
        final String worldId,
        final ViewProvenance provenance,
        final int layerMask,
        final ResolutionPolicy policy,
        final int minSectionY,
        final @Nullable EpochSnapshot pinnedSnapshot,
        final GoldLeafPitrService pitrService,
        final GoldLeafAuditService auditService,
        final Supplier<PaperCompatStatusSpi.@Nullable Provider> statusProviderSupplier,
        final BooleanSupplier tickThreadDetector,
        final IntFunction<String> stateSpecDecoder,
        final boolean replayAuditActions,
        final long targetTick,
        final long targetWallTimeMillis
    ) {
        this.worldId = Objects.requireNonNull(worldId, "worldId");
        this.provenance = Objects.requireNonNull(provenance, "provenance");
        this.layerMask = layerMask;
        this.policy = Objects.requireNonNull(policy, "policy");
        this.minSectionY = minSectionY;
        this.pinnedSnapshot = pinnedSnapshot;
        this.pitrService = Objects.requireNonNull(pitrService, "pitrService");
        this.auditService = Objects.requireNonNull(auditService, "auditService");
        this.statusProviderSupplier = Objects.requireNonNull(statusProviderSupplier, "statusProviderSupplier");
        this.tickThreadDetector = Objects.requireNonNull(tickThreadDetector, "tickThreadDetector");
        this.stateSpecDecoder = Objects.requireNonNull(stateSpecDecoder, "stateSpecDecoder");
        this.replayAuditActions = replayAuditActions;
        this.targetTick = targetTick;
        this.targetWallTimeMillis = targetWallTimeMillis;
    }

    @Override
    public ViewProvenance provenance() {
        return this.provenance;
    }

    @Override
    public boolean isClosed() {
        return this.closed.get();
    }

    @Override
    public @Nullable String getBlockState(final int x, final int y, final int z) {
        ensureOpen();
        if ((this.layerMask & WorldHistoryService.LAYER_VOXEL) == 0) {
            return null;
        }
        if (this.replayAuditActions && this.targetTick >= 0L) {
            final RegionAuditRing.PeekResult ramPeek =
                this.auditService.peekRecentBlockStateInRam(this.worldId, x, y, z, this.targetTick);
            if (ramPeek.status() == RegionAuditRing.PeekStatus.EXACT_STATE) {
                return this.stateSpecDecoder.apply(ramPeek.blockStateId());
            }
            if (this.policy != ResolutionPolicy.RAM_ONLY) {
                ensureOffTickForDisk("getBlockState(audit replay)");
                final Integer replayed = resolveAuditBlockStateOffTick(x, y, z, this.targetTick);
                if (replayed != null) {
                    return this.stateSpecDecoder.apply(replayed);
                }
            }
        }
        final int chunkX = Math.floorDiv(x, 16);
        final int chunkZ = Math.floorDiv(z, 16);
        final int[][] sections = resolveChunkSections(chunkX, chunkZ);
        if (sections == null) {
            return null;
        }
        final int sectionIdx = Math.floorDiv(y, 16) - this.minSectionY;
        if (sectionIdx < 0 || sectionIdx >= sections.length) {
            return "minecraft:air";
        }
        final int[] sec = sections[sectionIdx];
        if (sec == null || sec.length < 4096) {
            return "minecraft:air";
        }
        final int idx = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        return this.stateSpecDecoder.apply(sec[idx]);
    }

    @Override
    public int getHighestBlockY(final int x, final int z) {
        ensureOpen();
        if ((this.layerMask & WorldHistoryService.LAYER_VOXEL) == 0) {
            return Integer.MIN_VALUE;
        }
        final int chunkX = Math.floorDiv(x, 16);
        final int chunkZ = Math.floorDiv(z, 16);
        final int[][] sections = resolveChunkSections(chunkX, chunkZ);
        if (sections == null) {
            return Integer.MIN_VALUE;
        }
        final int lx = x & 15;
        final int lz = z & 15;
        for (int s = sections.length - 1; s >= 0; s--) {
            final int[] sec = sections[s];
            if (sec == null || sec.length < 4096) {
                continue;
            }
            for (int ly = 15; ly >= 0; ly--) {
                final int stateId = sec[(ly << 8) | (lz << 4) | lx];
                if (stateId > 0) {
                    return ((this.minSectionY + s) << 4) | ly;
                }
            }
        }
        return Integer.MIN_VALUE;
    }

    @Override
    public Map<String, byte[]> getContainerNbtInChunk(final int chunkX, final int chunkZ) {
        ensureOpen();
        if ((this.layerMask & WorldHistoryService.LAYER_BLOCK_ENTITY) == 0 || this.pinnedSnapshot == null) {
            return Map.of();
        }
        return checkoutImmutableLayerMap(LcpArchiveFormat.LAYER_BLOCK_ENTITY_TICK, this.worldId, chunkX, chunkZ);
    }

    @Override
    public byte @Nullable [] getContainerNbt(final int x, final int y, final int z) {
        ensureOpen();
        if ((this.layerMask & WorldHistoryService.LAYER_BLOCK_ENTITY) == 0 || this.pinnedSnapshot == null) {
            return null;
        }
        final Map<String, byte[]> chunkMap = getContainerNbtInChunk(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
        final byte[] found = chunkMap.get(x + "," + y + "," + z);
        return found != null ? found.clone() : null;
    }

    @Override
    public Map<String, byte[]> getEntityNbtInChunk(final int chunkX, final int chunkZ) {
        ensureOpen();
        if ((this.layerMask & WorldHistoryService.LAYER_ENTITY) == 0 || this.pinnedSnapshot == null) {
            return Map.of();
        }
        return checkoutImmutableLayerMap(LcpArchiveFormat.LAYER_ENTITY_POI, this.worldId, chunkX, chunkZ);
    }

    @Override
    public byte @Nullable [] getPlayerDataNbt(final UUID playerId) {
        ensureOpen();
        Objects.requireNonNull(playerId, "playerId");
        if ((this.layerMask & WorldHistoryService.LAYER_PLAYERDATA) == 0 || this.pinnedSnapshot == null) {
            return null;
        }
        ensureOffTickForDisk("getPlayerDataNbt");
        final int hash = playerId.hashCode();
        final int localIdx = hash & 1023;
        final int rx = (hash >>> 10) & 255;
        final int rz = (hash >>> 18) & 255;
        try {
            final Map<String, byte[]> map = this.pitrService.checkoutLayerNbt(
                LcpArchiveFormat.LAYER_PLAYERDATA,
                "global",
                rx,
                rz,
                localIdx,
                this.pinnedSnapshot
            );
            if (map == null) {
                return null;
            }
            final byte[] raw = map.get(playerId + ".dat");
            return raw != null ? raw.clone() : null;
        } catch (final IOException ex) {
            throw new UncheckedIOException("Failed reading historical playerdata for " + playerId, ex);
        }
    }

    @Override
    public @Nullable TemporalEntityStatus getEntityStatus(final UUID entityId) {
        ensureOpen();
        Objects.requireNonNull(entityId, "entityId");
        final PaperCompatStatusSpi.Provider status = this.statusProviderSupplier.get();
        if (status == null || !status.isStatusPlaneActive()) {
            return null;
        }
        final TimestampedEntityStatus found;
        if (this.targetTick >= 0L) {
            found = status.getEntityStatusAtTick(entityId, this.targetTick);
        } else if (this.targetWallTimeMillis > 0L) {
            found = status.getEntityStatusAtWallTime(entityId, this.targetWallTimeMillis);
        } else {
            return null;
        }
        return found != null ? GoldLeafWorldHistoryService.toTemporalEntityStatus(found) : null;
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            synchronized (this.cursorLock) {
                this.hasCursorChunk = false;
                this.cursorSections = null;
            }
            if (this.pinnedSnapshot != null) {
                this.pitrService.unpinEpoch(this.pinnedSnapshot.epochId());
            }
        }
    }

    private int @Nullable [][] resolveChunkSections(final int chunkX, final int chunkZ) {
        synchronized (this.cursorLock) {
            if (this.hasCursorChunk && this.cursorChunkX == chunkX && this.cursorChunkZ == chunkZ) {
                return this.cursorSections;
            }
        }
        if (this.pinnedSnapshot == null) {
            if (this.policy == ResolutionPolicy.RAM_ONLY) {
                return this.pitrService.peekStagedChunkVoxels(this.worldId, chunkX, chunkZ);
            }
            return null;
        }
        ensureOffTickForDisk("checkoutChunkVoxels");
        try {
            int[][] loaded;
            try {
                loaded = this.pitrService.checkoutChunkVoxelsWithBaseFallback(
                    this.worldId, chunkX, chunkZ, this.pinnedSnapshot
                );
            } catch (final LcpArchiveFormat.LcpCorruptionException elidedEx) {
                final io.github.dailystruggle.anvil.pitr.LcpArchiveEngine pitrEng =
                    this.pitrService.engineForAuditLink();
                if (!this.auditService.isActive() || pitrEng == null) {
                    throw elidedEx;
                }
                final long anchorTick = this.pitrService.auditTickForEpoch(this.pinnedSnapshot.parentEpochId());
                final var res = this.auditService.checkoutElidedEpochChunkAtomicOffTick(
                    new io.github.dailystruggle.anvil.recovery.CrossPlaneRecoveryEngine(),
                    pitrEng,
                    this.worldId,
                    chunkX,
                    chunkZ,
                    this.pinnedSnapshot.epochId(),
                    anchorTick,
                    this.minSectionY,
                    this.pitrService.liveBaseChunkProvider()
                );
                if (!res.provenance().allowsAutomaticDiskPersistence() || res.chunkSectionsYzx() == null) {
                    throw elidedEx;
                }
                loaded = res.chunkSectionsYzx();
            }
            synchronized (this.cursorLock) {
                if (!this.closed.get()) {
                    this.hasCursorChunk = true;
                    this.cursorChunkX = chunkX;
                    this.cursorChunkZ = chunkZ;
                    this.cursorSections = loaded;
                }
            }
            return loaded;
        } catch (final IOException ex) {
            throw new UncheckedIOException(
                "Failed checking out historical chunk (" + chunkX + "," + chunkZ + ") at epoch "
                    + this.pinnedSnapshot.epochId(),
                ex
            );
        }
    }

    private Map<String, byte[]> checkoutImmutableLayerMap(
        final int layerId,
        final String worldId,
        final int chunkX,
        final int chunkZ
    ) {
        ensureOffTickForDisk("checkoutLayerNbt");
        final int rx = Math.floorDiv(chunkX, 32);
        final int rz = Math.floorDiv(chunkZ, 32);
        final int localIdx = ((chunkZ & 31) << 5) | (chunkX & 31);
        try {
            final Map<String, byte[]> raw = this.pitrService.checkoutLayerNbt(
                layerId, worldId, rx, rz, localIdx, this.pinnedSnapshot
            );
            if (raw == null || raw.isEmpty()) {
                return Map.of();
            }
            final Map<String, byte[]> copy = new LinkedHashMap<>(raw.size());
            for (final Map.Entry<String, byte[]> e : raw.entrySet()) {
                copy.put(e.getKey(), e.getValue() != null ? e.getValue().clone() : new byte[0]);
            }
            return Collections.unmodifiableMap(copy);
        } catch (final IOException ex) {
            throw new UncheckedIOException(
                "Failed reading historical layer " + layerId + " at chunk (" + chunkX + "," + chunkZ + ")",
                ex
            );
        }
    }

    private @Nullable Integer resolveAuditBlockStateOffTick(
        final int x,
        final int y,
        final int z,
        final long maxTick
    ) {
        if (!this.auditService.isActive()) {
            return null;
        }
        try {
            final long minAuditTick =
                (this.pinnedSnapshot != null
                    && this.pinnedSnapshot.anchorTick() >= 0L
                    && this.pinnedSnapshot.anchorTick() <= maxTick)
                    ? this.pinnedSnapshot.anchorTick()
                    : 0L;
            final boolean useMerkleSkip = this.pinnedSnapshot != null && minAuditTick > 0L;
            final List<AuditEvent> events = this.auditService.inspectBlockOffTick(
                this.worldId, x, y, z, minAuditTick, maxTick, useMerkleSkip
            ).events();
            AuditEvent latest = null;
            for (final AuditEvent e : events) {
                if (e.tick() > maxTick) {
                    continue;
                }
                if (e.action() != LcauArchiveFormat.ACTION_BLOCK_BREAK
                    && e.action() != LcauArchiveFormat.ACTION_BLOCK_PLACE
                    && e.action() != LcauArchiveFormat.ACTION_BLOCK_CHANGE) {
                    continue;
                }
                if (latest == null || e.tick() >= latest.tick()) {
                    latest = e;
                }
            }
            return latest != null ? latest.newState() : null;
        } catch (final IOException ex) {
            throw new UncheckedIOException("Failed replaying audit actions at (" + x + "," + y + "," + z + ")", ex);
        }
    }

    private void ensureOpen() {
        if (this.closed.get()) {
            throw new IllegalStateException("TemporalWorldView is closed");
        }
    }

    private void ensureOffTickForDisk(final String operation) {
        if (this.tickThreadDetector.getAsBoolean()) {
            throw new IllegalStateException(
                "S-005: cold TemporalWorldView disk checkout (" + operation + ") is prohibited on tick threads; read off-tick"
            );
        }
    }
}
