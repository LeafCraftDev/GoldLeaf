package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.patches.nbt_rw.FastNBTParser;
import ca.spottedleaf.moonrise.spi.ChunkResidencySpi;
import ca.spottedleaf.moonrise.spi.DirectSectionSerializationSpi;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.LinuxPageCacheAdvisor;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardEngine;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardLeaseTable;
import dev.leafcraft.goldleaf.sharding.ShardingBootstrapRegistrar;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.LcaRegionReader;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.IntFunction;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.nbt.Tag;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 {@code .lca} ({@code LCA-ICD-3.0}) disk storage provider backed by
 * {@link LcaRegionFileStorage} ({@code goldleaf-ADR-005} Stage 1).
 *
 * <p>Handles {@code region/}, {@code entities/}, and {@code poi/} folders transparently by
 * inferring the {@code storageKind} from the target directory path, with zero references to
 * {@code ServerLevel} or tick-thread state ({@code DSN-3}, {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-030, goldleaf-ADR-038, goldleaf-ADR-040, anvil-api-ADR-007
 * @trace S-002, S-004, S-005
 */
public final class LcaRegionStorageProvider implements RegionStorageProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(LcaRegionStorageProvider.class);
    private static final int DEFAULT_MIN_SECTION_Y = -4;
    private static final int DEFAULT_SECTION_COUNT = 24;
    private static final int DEFAULT_DATA_VERSION = 4189;
    private static final double DEFAULT_COMPACT_THRESHOLD = 0.35;

    private final Path folder;
    private final LcaRegionFileStorage storage;
    private final String worldId;
    private final boolean isRegionVoxelStorage;
    private final AtomicLong directCoWWriteBypasses = new AtomicLong();
    private final AtomicLong postWriteResidencyReadBacks = new AtomicLong();
    private final LongAdder fencedRemoteWritesSkipped = new LongAdder();
    private final LongAdder overlapDeltasApplied = new LongAdder();
    private final Object prioritizedDictSyncLock = new Object();
    private final AtomicInteger lastBoundPrioritizedDictVersion = new AtomicInteger(-1);
    private final Set<Long> subscribedRemoteRegions = ConcurrentHashMap.newKeySet();
    private final Set<Long> pendingAuditFlushRegions = ConcurrentHashMap.newKeySet();
    private final Set<Path> pendingPageCacheEvictions = ConcurrentHashMap.newKeySet();
    private final LinuxPageCacheAdvisor pageCacheAdvisor = new LinuxPageCacheAdvisor(LcaRegionStorageProvider::pageCacheAdvisorConfig);
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean(false);

    private static LinuxPageCacheAdvisor.Config pageCacheAdvisorConfig() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.nativeAccel == null) {
            return LinuxPageCacheAdvisor.Config.defaults();
        }
        return new LinuxPageCacheAdvisor.Config(
            cfg.nativeAccel.pageCacheAdvisorEnabled,
            cfg.nativeAccel.pageCacheAdvisorAutoDetectCgroupV2,
            Math.max(0L, cfg.nativeAccel.pageCacheAdvisorMinFileBytes)
        );
    }

    public LinuxPageCacheAdvisor pageCacheAdvisor() {
        return this.pageCacheAdvisor;
    }

    /**
     * Advises the Linux kernel to drop OS page-cache pages for the region file containing
     * {@code (chunkX, chunkZ)} when invoked off tick threads ({@code S-005}, {@code goldleaf-ADR-038}).
     */
    public boolean adviseRegionPageCacheOffThread(final int chunkX, final int chunkZ) {
        if (TickThread.isTickThread() || !this.pageCacheAdvisor.isActive()) {
            return false;
        }
        return this.pageCacheAdvisor.adviseEvictedRegion(regionFilePath(chunkX, chunkZ));
    }

    public LcaRegionStorageProvider(final Path folder, final LcaRegionFileStorage storage) {
        this(folder, storage, inferWorldId(folder), LcaRegionFileStorage.inferStorageKindFromPath(folder) == 0);
    }

    public LcaRegionStorageProvider(
        final Path folder,
        final LcaRegionFileStorage storage,
        final @Nullable String worldId,
        final boolean isRegionVoxelStorage
    ) {
        this.folder = Objects.requireNonNull(folder, "folder");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.worldId = (worldId != null && !worldId.isBlank()) ? worldId : inferWorldId(folder);
        this.isRegionVoxelStorage = isRegionVoxelStorage;
        if (this.isRegionVoxelStorage) {
            if (this.storage.storageKind() == 0 && net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.size() > 0) {
                this.lastBoundPrioritizedDictVersion.set(
                    GoldLeafPrioritizedLcaDictionary.get().syncTo(
                        this.storage, this.lastBoundPrioritizedDictVersion.get()
                    )
                );
            }
            LcaResidencyManager.global().registerStorageProvider(this.worldId, this);
        }
    }

    public static LcaRegionStorageProvider open(
        final Path folder,
        final GoldLeafConfig.Storage storageConfig
    ) {
        return open(folder, storageConfig, null);
    }

    public static LcaRegionStorageProvider open(
        final Path folder,
        final GoldLeafConfig.Storage storageConfig,
        final @Nullable String worldId
    ) {
        Objects.requireNonNull(folder, "folder");
        Objects.requireNonNull(storageConfig, "storageConfig");
        final int storageKind = LcaRegionFileStorage.inferStorageKindFromPath(folder);
        final LcaRegionFileStorage lca = new LcaRegionFileStorage(
            folder,
            storageKind,
            DEFAULT_MIN_SECTION_Y,
            DEFAULT_SECTION_COUNT,
            DEFAULT_DATA_VERSION,
            storageConfig.autoMigrateMca,
            storageConfig.backupMigratedMca,
            Math.max(1, storageConfig.maxOpenRegions),
            DEFAULT_COMPACT_THRESHOLD
        );
        try {
            // Commit each chunk immediately to the OS page cache via CoW positional FileChannel.write
            // (matching vanilla .mca durability and preventing data loss when Folia's RegionShutdownThread
            // exits with 0 active regions), while avoiding 6+ MiB G1GC humongous read-ahead arrays.
            lca.configureBufferedIo(false, 1, 4096, false, 4);
        } catch (final IOException ex) {
            LOGGER.warn("Failed to configure buffered I/O on .lca storage {}", folder, ex);
        }
        // Match vanilla Paper/Folia .mca shutdown behavior: flush all pending writes to OS page cache
        // on close, and only issue per-file channel.force(false) fdatasync when explicitly requested.
        lca.setForceSyncOnClose(Boolean.getBoolean("leafanvil.fsync.onClose"));
        return new LcaRegionStorageProvider(folder, lca, worldId, storageKind == 0);
    }

    static String inferWorldId(final Path folder) {
        final Path parent = folder.getParent();
        if (parent != null && parent.getFileName() != null) {
            final String name = parent.getFileName().toString();
            final Path grandParent = parent.getParent();
            final Path greatGrandParent = grandParent != null ? grandParent.getParent() : null;
            if (grandParent != null && grandParent.getFileName() != null
                && greatGrandParent != null && greatGrandParent.getFileName() != null
                && "dimensions".equalsIgnoreCase(greatGrandParent.getFileName().toString())) {
                return grandParent.getFileName().toString() + ":" + name;
            }
            if ("DIM-1".equalsIgnoreCase(name)) {
                return "minecraft:the_nether";
            }
            if ("DIM1".equalsIgnoreCase(name)) {
                return "minecraft:the_end";
            }
            if ("world".equalsIgnoreCase(name)) {
                return LcaResidencyManager.DEFAULT_WORLD_ID;
            }
        }
        return parent != null ? parent.toAbsolutePath().normalize().toString() : folder.toAbsolutePath().normalize().toString();
    }

    public String worldId() {
        return this.worldId;
    }

    public long directCoWWriteBypasses() {
        return this.directCoWWriteBypasses.get();
    }

    public long postWriteResidencyReadBacks() {
        return this.postWriteResidencyReadBacks.get();
    }

    public long fencedRemoteWritesSkipped() {
        return this.fencedRemoteWritesSkipped.sum();
    }

    public String storageCategory() {
        final Path name = this.folder.getFileName();
        return name != null ? name.toString() : "region";
    }

    private Path regionFilePath(final int chunkX, final int chunkZ) {
        return this.folder.resolve("r." + (chunkX >> 5) + "." + (chunkZ >> 5) + ".lca");
    }

    private boolean isRemotelyLeasedForWriteFence(final int chunkX, final int chunkZ) {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.sharding == null || !cfg.sharding.enabled
            || cfg.sharding.storage == null || !cfg.sharding.storage.enforceLeaseWriteFence) {
            return false;
        }
        final RegionShardFence fence = RegionShardFence.get();
        if (fence == null) {
            return false;
        }
        final int rawShift = TickRegions.getRegionChunkShift();
        final int sectionShift = rawShift >= 31 ? 4 : rawShift;
        final int sectionX = chunkX >> sectionShift;
        final int sectionZ = chunkZ >> sectionShift;
        if (fence instanceof GoldLeafShardLeaseTable table) {
            return table.resolveRemoteShardIdForWorld(this.worldId, sectionX, sectionZ) != null;
        }
        return fence.isRemoteLeasedSection(null, sectionX, sectionZ);
    }

    private void notifyDirtyRegionForColdSync(final int chunkX, final int chunkZ) {
        final GoldLeafPitrService pitr = GoldLeafPitrService.global();
        if (pitr.isActive()) {
            stageChunkForPitrOffTick(pitr, chunkX, chunkZ);
        }
        final dev.leafcraft.goldleaf.audit.GoldLeafAuditService audit =
            dev.leafcraft.goldleaf.audit.GoldLeafAuditService.global();
        if (audit.isActive()) {
            final int rx = chunkX >> 5;
            final int rz = chunkZ >> 5;
            audit.notifyChunkSavedOffTick(this.worldId, rx, rz);
            if (this.pendingAuditFlushRegions.size() < 1024) {
                this.pendingAuditFlushRegions.add((((long) rx) << 32) | (rz & 0xFFFF_FFFFL));
            }
        }
        final ShardedColdStorageCoordinator coordinator = ShardedColdStorageCoordinator.getActive();
        if (coordinator == null) {
            return;
        }
        coordinator.markDirtyRegion(
            this.worldId,
            storageCategory(),
            chunkX >> 5,
            chunkZ >> 5,
            regionFilePath(chunkX, chunkZ),
            this
        );
    }

    /**
     * Reads current chunk block-state IDs directly from {@code .lca} off-tick without regionizer
     * hydration ({@code goldleaf-ADR-054}, {@code goldleaf-ADR-058} {@code SUB-06}, {@code S-005}).
     */
    public int @Nullable [][] readChunkVoxelsDirectOffTick(final int chunkX, final int chunkZ) throws IOException {
        if (TickThread.isTickThread()) {
            throw new IllegalStateException("S-005 violation: readChunkVoxelsDirectOffTick called on tick thread");
        }
        if (!this.isRegionVoxelStorage || this.closed.get()) {
            return null;
        }
        final LcaRegionReader.DirectOffHeapChunkView view = this.storage.readDirectOffHeapChunkView(
            chunkX,
            chunkZ,
            LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
        );
        if (view == null || view.sectionCount() <= 0) {
            return null;
        }
        final int sectionCount = view.sectionCount();
        final int[][] sections = new int[sectionCount][4096];
        for (int s = 0; s < sectionCount; s++) {
            final int uniform = view.resolveUniformRuntimeStateId(s);
            if (uniform >= 0) {
                if (uniform != 0) {
                    java.util.Arrays.fill(sections[s], uniform);
                }
                continue;
            }
            final io.github.dailystruggle.anvil.LcaBlockSection.OffHeapSectionSlice slice =
                view.trySliceOffHeapSection(s);
            if (slice != null) {
                io.github.dailystruggle.anvil.LcaSectionBacking.fromOffHeapSectionSlice(
                    slice, id -> id != 0, id -> false, id -> false
                ).materializeEphemeralStateIds(sections[s], null);
            }
        }
        return sections;
    }

    /**
     * Captures the pre-mutation chunk baseline once before first {@code .lca} overwrite when
     * {@code SUB-06} {@code copy-on-first-edit} is active ({@code goldleaf-ADR-058}, {@code S-005}).
     */
    private void captureCopyOnFirstEditBaselineBeforeWrite(final int chunkX, final int chunkZ) {
        if (!this.isRegionVoxelStorage || this.closed.get()) {
            return;
        }
        final GoldLeafPitrService pitr = GoldLeafPitrService.global();
        if (!pitr.isActive()
            || !pitr.isCopyOnFirstEditEnabled()
            || pitr.isChunkEnrolled(this.worldId, chunkX, chunkZ)) {
            return;
        }
        try {
            final int[][] preMutation = readChunkVoxelsDirectOffTick(chunkX, chunkZ);
            if (preMutation != null) {
                pitr.stageCopyOnFirstEditBaselineOffTick(this.worldId, chunkX, chunkZ, preMutation);
            }
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn(
                "[GoldLeaf-PITR S-004] Copy-on-first-edit pre-overwrite baseline capture failed for {} ({},{})",
                this.worldId, chunkX, chunkZ, ex
            );
        }
    }

    private void stageChunkForPitrOffTick(
        final GoldLeafPitrService pitr,
        final int chunkX,
        final int chunkZ
    ) {
        if (this.closed.get()) {
            return;
        }
        try {
            if (this.isRegionVoxelStorage) {
                final LcaRegionReader.DirectOffHeapChunkView view = this.storage.readDirectOffHeapChunkView(
                    chunkX,
                    chunkZ,
                    LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
                );
                if (view == null) {
                    return;
                }
                final int sectionCount = view.sectionCount();
                if (sectionCount <= 0) {
                    return;
                }
                final int[][] sections = new int[sectionCount][4096];
                for (int s = 0; s < sectionCount; s++) {
                    final int uniform = view.resolveUniformRuntimeStateId(s);
                    if (uniform >= 0) {
                        if (uniform != 0) {
                            java.util.Arrays.fill(sections[s], uniform);
                        }
                        continue;
                    }
                    final io.github.dailystruggle.anvil.LcaBlockSection.OffHeapSectionSlice slice =
                        view.trySliceOffHeapSection(s);
                    if (slice != null) {
                        io.github.dailystruggle.anvil.LcaSectionBacking.fromOffHeapSectionSlice(
                            slice, id -> id != 0, id -> false, id -> false
                        ).materializeEphemeralStateIds(sections[s], null);
                    }
                }
                pitr.stageChunkVoxelsOffTick(this.worldId, chunkX, chunkZ, sections);
                // Layer 1 (block entities / containers + chunk biomes metadata) PITR staging (ADR-054)
                final byte[] rawChunkNbt = readChunkNbtPayload(chunkX, chunkZ);
                if (rawChunkNbt != null && rawChunkNbt.length > 0) {
                    final Map<String, byte[]> layer1Entries = extractLayer1MetadataForPitr(rawChunkNbt);
                    if (!layer1Entries.isEmpty()) {
                        final int localIdx = ((chunkZ & 31) << 5) | (chunkX & 31);
                        pitr.stageLayerNbtOffTick(
                            io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.LAYER_BLOCK_ENTITY_TICK,
                            this.worldId,
                            chunkX >> 5,
                            chunkZ >> 5,
                            localIdx,
                            layer1Entries
                        );
                    }
                }
            } else {
                final byte[] raw = readChunkNbtPayload(chunkX, chunkZ);
                if (raw != null && raw.length > 0) {
                    final int localIdx = ((chunkZ & 31) << 5) | (chunkX & 31);
                    pitr.stageLayerNbtOffTick(
                        io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.LAYER_ENTITY_POI,
                        this.worldId,
                        chunkX >> 5,
                        chunkZ >> 5,
                        localIdx,
                        Map.of(storageCategory(), raw)
                    );
                }
            }
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-PITR S-004] Off-tick snapshot staging failed for {} ({}, {})",
                this.worldId, chunkX, chunkZ, ex
            );
        }
    }

    /** Extracts serialized per-block-entity NBT compounds keyed by {@code "x,y,z"} from uncompressed chunk NBT. */
    public static Map<String, byte[]> extractBlockEntitiesForPitr(final byte[] uncompressedChunkNbt) throws IOException {
        final CompoundTag root = NbtIo.read(
            new DataInputStream(new ByteArrayInputStream(uncompressedChunkNbt)),
            NbtAccounter.unlimitedHeap()
        );
        return extractBlockEntitiesForPitr(root);
    }

    /** Extracts serialized per-block-entity NBT compounds keyed by {@code "x,y,z"} from a parsed chunk NBT root. */
    public static Map<String, byte[]> extractBlockEntitiesForPitr(final @Nullable CompoundTag root) throws IOException {
        if (root == null || !root.contains("block_entities")) {
            return Map.of();
        }
        final ListTag list = root.getListOrEmpty("block_entities");
        if (list.isEmpty()) {
            return Map.of();
        }
        final Map<String, byte[]> out = new java.util.LinkedHashMap<>(list.size());
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
        for (final Tag entry : list) {
            if (!(entry instanceof CompoundTag be)) {
                continue;
            }
            final int bx = be.getIntOr("x", 0);
            final int by = be.getIntOr("y", 0);
            final int bz = be.getIntOr("z", 0);
            baos.reset();
            try (DataOutputStream dos = new DataOutputStream(baos)) {
                NbtIo.write(be, dos);
            }
            out.put(bx + "," + by + "," + bz, baos.toByteArray());
        }
        return out;
    }

    /**
     * Extracts Layer 1 PITR metadata (per-block-entity NBT compounds plus compact section biome palettes
     * under {@link io.github.dailystruggle.anvil.pitr.LcaPitrCli#BIOMES_METADATA_KEY}) in a single NBT parse.
     */
    @SuppressWarnings("java:S2583") // NbtIo.read() is @NullMarked but guarded defensively for truncated/mock streams
    public static Map<String, byte[]> extractLayer1MetadataForPitr(final byte[] uncompressedChunkNbt) throws IOException {
        final CompoundTag root = NbtIo.read(
            new DataInputStream(new ByteArrayInputStream(uncompressedChunkNbt)),
            NbtAccounter.unlimitedHeap()
        );
        if (root == null) {
            return Map.of();
        }
        final Map<String, byte[]> blockEntities = extractBlockEntitiesForPitr(root);
        final byte[] biomesPayload = extractBiomesForPitr(root);
        if (blockEntities.isEmpty() && biomesPayload == null) {
            return Map.of();
        }
        final Map<String, byte[]> out = new java.util.LinkedHashMap<>(blockEntities.size() + 1);
        out.putAll(blockEntities);
        if (biomesPayload != null && biomesPayload.length > 0) {
            out.put(io.github.dailystruggle.anvil.pitr.LcaPitrCli.BIOMES_METADATA_KEY, biomesPayload);
        }
        return out;
    }

    /** Encodes per-section biome palettes and bit-packed indices from chunk NBT for lossless PITR checkout. */
    public static byte @Nullable [] extractBiomesForPitr(final @Nullable CompoundTag root) throws IOException {
        if (root == null || !root.contains("sections")) {
            return null;
        }
        final ListTag sections = root.getListOrEmpty("sections");
        if (sections.isEmpty()) {
            return null;
        }
        final int minSecY = root.getIntOr("yPos", DEFAULT_MIN_SECTION_Y);
        int maxIdx = -1;
        for (final Tag t : sections) {
            if (t instanceof CompoundTag sc && sc.contains("biomes")) {
                final int idx = sc.getByteOr("Y", (byte) 0) - minSecY;
                if (idx >= 0 && idx < 64 && idx > maxIdx) {
                    maxIdx = idx;
                }
            }
        }
        if (maxIdx < 0) {
            return null;
        }
        final io.github.dailystruggle.anvil.pitr.LcaPitrCli.SectionBiomes[] arr =
            new io.github.dailystruggle.anvil.pitr.LcaPitrCli.SectionBiomes[maxIdx + 1];
        for (final Tag t : sections) {
            if (!(t instanceof CompoundTag sc) || !sc.contains("biomes")) {
                continue;
            }
            final int idx = sc.getByteOr("Y", (byte) 0) - minSecY;
            if (idx < 0 || idx >= arr.length) {
                continue;
            }
            final CompoundTag biomesTag = sc.getCompoundOrEmpty("biomes");
            final ListTag paletteTag = biomesTag.getListOrEmpty("palette");
            if (paletteTag.isEmpty()) {
                continue;
            }
            final java.util.List<String> palette = new java.util.ArrayList<>(paletteTag.size());
            for (int i = 0; i < paletteTag.size(); i++) {
                palette.add(paletteTag.getStringOr(i, "minecraft:plains"));
            }
            final long[] data = biomesTag.getLongArray("data").orElse(null);
            arr[idx] = new io.github.dailystruggle.anvil.pitr.LcaPitrCli.SectionBiomes(palette, data);
        }
        final java.util.List<io.github.dailystruggle.anvil.pitr.LcaPitrCli.SectionBiomes> out =
            new java.util.ArrayList<>(arr.length);
        for (final var sb : arr) {
            out.add(sb != null ? sb : new io.github.dailystruggle.anvil.pitr.LcaPitrCli.SectionBiomes(
                java.util.List.of("minecraft:plains"), null
            ));
        }
        return io.github.dailystruggle.anvil.pitr.LcaPitrCli.encodeBiomesMetadata(out);
    }

    private void hydrateFromColdStoreIfMissing(final int chunkX, final int chunkZ) throws IOException {
        notifyRemoteRegionSubscriptionIfNeeded(chunkX, chunkZ);
        final ShardedColdStorageCoordinator coordinator = ShardedColdStorageCoordinator.getActive();
        if (coordinator == null || isRemotelyLeasedForWriteFence(chunkX, chunkZ)) {
            return;
        }
        coordinator.hydrateIfMissingLocally(
            this.worldId,
            storageCategory(),
            chunkX >> 5,
            chunkZ >> 5,
            regionFilePath(chunkX, chunkZ),
            this
        );
    }

    private void notifyRemoteRegionSubscriptionIfNeeded(final int chunkX, final int chunkZ) {
        if (!this.isRegionVoxelStorage) {
            return;
        }
        final GoldLeafShardEngine engine = ShardingBootstrapRegistrar.getActiveEngine();
        if (engine == null) {
            return;
        }
        final int rawShift = TickRegions.getRegionChunkShift();
        final int sectionShift = rawShift >= 31 ? 4 : rawShift;
        final String remoteOwner = engine.leaseTable().resolveRemoteShardIdForWorld(
            this.worldId,
            chunkX >> sectionShift,
            chunkZ >> sectionShift
        );
        if (remoteOwner == null) {
            return;
        }
        final int regionX = chunkX >> 5;
        final int regionZ = chunkZ >> 5;
        final long regionKey = CoordinateUtils.getChunkKey(regionX, regionZ);
        if (this.subscribedRemoteRegions.add(regionKey)) {
            engine.subscribeToRegion(
                this.worldId,
                regionX,
                regionZ,
                remoteOwner,
                GoldLeafShardEngine.DEFAULT_REGION_SUBSCRIPTION_TTL_MS
            );
        }
    }

    /**
     * Unsubscribes this storage provider from packed {@code 0x10} updates for a non-owned region
     * when it is unloaded or evicted from local memory/NVMe ({@code S-002}).
     */
    public void unsubscribeRemoteRegion(final int regionX, final int regionZ) {
        final long regionKey = CoordinateUtils.getChunkKey(regionX, regionZ);
        if (!this.subscribedRemoteRegions.remove(regionKey)) {
            return;
        }
        final GoldLeafShardEngine engine = ShardingBootstrapRegistrar.getActiveEngine();
        if (engine != null) {
            engine.unsubscribeFromRegion(this.worldId, regionX, regionZ);
        }
    }

    public Path folder() {
        return this.folder;
    }

    public LcaRegionFileStorage delegate() {
        return this.storage;
    }

    /**
     * Strictly non-blocking in-memory chunk presence check safe for Folia region tick threads
     * ({@code goldleaf-ADR-040}, {@code S-005}).
     */
    public LcaRegionFileStorage.PresenceState tryCheckPresenceNonBlocking(final int chunkX, final int chunkZ) {
        if (this.closed.get() || !this.isRegionVoxelStorage) {
            return LcaRegionFileStorage.PresenceState.ABSENT;
        }
        return this.storage.tryCheckPresenceNonBlocking(chunkX, chunkZ);
    }

    /**
     * Bound off-heap {@code .lca} view paired with decoded metadata for zero-hydration visual
     * streaming ({@code goldleaf-ADR-040}). Must be called strictly on off-tick I/O workers
     * ({@code S-005}).
     */
    public record VisualStreamReadPayload(
        LcaRegionReader.@Nullable DirectOffHeapChunkView view,
        LcaDecodedChunkMeta meta,
        VramChunkTierCache.@Nullable VramCachedChunk vramChunk
    ) {
        public VisualStreamReadPayload(
            final LcaRegionReader.DirectOffHeapChunkView view,
            final LcaDecodedChunkMeta meta
        ) {
            this(view, meta, null);
        }

        public static VisualStreamReadPayload fromVram(final VramChunkTierCache.VramCachedChunk vramChunk) {
            return new VisualStreamReadPayload(null, vramChunk.meta(), vramChunk);
        }
    }

    public @Nullable VisualStreamReadPayload readDirectOffHeapForVisualStream(
        final int chunkX,
        final int chunkZ
    ) throws IOException {
        if (this.closed.get() || !this.isRegionVoxelStorage) {
            return null;
        }
        final VramChunkTierCache vram = VramChunkTierCache.global();
        final VramChunkTierCache.VramCachedChunk vramHit = vram.tryRead(this.worldId, chunkX, chunkZ);
        if (vramHit != null) {
            return VisualStreamReadPayload.fromVram(vramHit);
        }
        final LcaRegionReader.DirectOffHeapChunkView raw = this.storage.readDirectOffHeapChunkView(
            chunkX,
            chunkZ,
            LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
        );
        if (raw == null) {
            return null;
        }
        final LcaRegionReader.DirectOffHeapChunkView bound = raw.bind();
        if (bound == null || bound.directMeta() == null) {
            return null;
        }
        final LcaDecodedChunkMeta meta = bound.directMeta();
        if (isFullChunkStatus(meta.statusName()) && vram.isActive()) {
            vram.putCleanFrame(this.worldId, chunkX, chunkZ, bound.materializeSnapshot(), meta);
        }
        return new VisualStreamReadPayload(bound, meta);
    }

    @Override
    public boolean doesRegionFileNotExistNoIO(final int chunkX, final int chunkZ) {
        // Defer to readData() on Moonrise I/O threads so .lca / legacy .mca lookup stays authoritative
        return false;
    }

    @Override
    public MoonriseRegionFileIO.RegionDataController.WriteData startWrite(
        final int chunkX,
        final int chunkZ,
        final @Nullable CompoundTag compound
    ) throws IOException {
        if (isRemotelyLeasedForWriteFence(chunkX, chunkZ)) {
            if (compound != null
                && compound.paper$getDirectLoadAttachment() instanceof LcaDirectSectionSerializer.DirectFreshLcaWritePayload freshPayload) {
                freshPayload.releaseResources();
            }
            this.fencedRemoteWritesSkipped.increment();
            return new MoonriseRegionFileIO.RegionDataController.WriteData(
                compound,
                MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.WRITE,
                null,
                ignoredRegionFile -> {
                }
            );
        }

        if (compound == null) {
            return new MoonriseRegionFileIO.RegionDataController.WriteData(
                null,
                MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.DELETE,
                null,
                null
            );
        }

        if (compound.getBooleanOr(LcaRegionFileStorage.DIRECT_COW_COMMITTED_TAG, false)) {
            this.directCoWWriteBypasses.incrementAndGet();
            return new MoonriseRegionFileIO.RegionDataController.WriteData(
                compound,
                MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.WRITE,
                null,
                ignoredRegionFile -> {
                }
            );
        }

        final Object directAttachment = compound.paper$getDirectLoadAttachment();
        if (directAttachment instanceof LcaDirectSectionSerializer.DirectFreshLcaWritePayload freshPayload) {
            final boolean isFullStatus = isFullChunkStatus(freshPayload.statusName());
            return new MoonriseRegionFileIO.RegionDataController.WriteData(
                compound,
                MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.WRITE,
                null,
                ignoredRegionFile -> {
                    final VramChunkTierCache vram = VramChunkTierCache.global();
                    final long writeToken = vram.beginWrite(this.worldId, chunkX, chunkZ);
                    boolean ssdTouched = false;
                    try {
                        syncPrioritizedDictionaryIfNeeded();
                        captureCopyOnFirstEditBaselineBeforeWrite(chunkX, chunkZ);
                        ssdTouched = true;
                        this.storage.writeFreshChunkDirectOffHeap(
                            chunkX,
                            chunkZ,
                            freshPayload.dataVersion(),
                            freshPayload.lastUpdate(),
                            freshPayload.inhabitedTime(),
                            freshPayload.statusName(),
                            freshPayload.blockPalettes(),
                            freshPayload.offHeapLca(),
                            freshPayload.preEncodedLca(),
                            freshPayload.preEncodedFlatBytes(),
                            freshPayload.preEncodedFlatBits(),
                            freshPayload.preResolvedDictIds(),
                            freshPayload.precomputedOctreeMasks(),
                            freshPayload.hasPrecomputedOctreeMask(),
                            freshPayload.blockData(),
                            freshPayload.biomePalettes(),
                            freshPayload.preResolvedBiomeDictIds(),
                            freshPayload.biomeData(),
                            freshPayload.skyLights(),
                            freshPayload.blockLights(),
                            freshPayload.residualTail(),
                            freshPayload.onFlushComplete()
                        );
                        this.directCoWWriteBypasses.incrementAndGet();
                        notifyDirtyRegionForColdSync(chunkX, chunkZ);
                        if (!isFullStatus || !shouldPopulateResidencyOnIo()) {
                            LcaResidencyManager.global().evictResidencyCacheOnly(this.worldId, chunkX, chunkZ);
                        } else {
                            installColdFrameIfResidencyActive(chunkX, chunkZ);
                        }
                        commitVramAfterSsdWrite(vram, writeToken, chunkX, chunkZ, isFullStatus);
                    } catch (final Throwable t) {
                        vram.abortWrite(writeToken, this.worldId, chunkX, chunkZ, !ssdTouched);
                        freshPayload.releaseResources();
                        throw t;
                    }
                }
            );
        }

        final ByteArrayOutputStream rawOut = new ByteArrayOutputStream(8192);
        try (DataOutputStream dataOut = new DataOutputStream(rawOut)) {
            NbtIo.write(compound, dataOut);
        }
        final byte[] nbtBytes = rawOut.toByteArray();

        final boolean isFullStatus = isFullChunkStatus(compound.getStringOr("Status", ""));
        return new MoonriseRegionFileIO.RegionDataController.WriteData(
            compound,
            MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.WRITE,
            null,
            ignoredRegionFile -> {
                final VramChunkTierCache vram = VramChunkTierCache.global();
                final long writeToken = vram.beginWrite(this.worldId, chunkX, chunkZ);
                boolean ssdTouched = false;
                try {
                    captureCopyOnFirstEditBaselineBeforeWrite(chunkX, chunkZ);
                    ssdTouched = true;
                    this.storage.writeChunkNbtBytes(chunkX, chunkZ, nbtBytes, 0, nbtBytes.length);
                    notifyDirtyRegionForColdSync(chunkX, chunkZ);
                    if (!isFullStatus || !shouldPopulateResidencyOnIo()) {
                        // Never pin incomplete ProtoChunk frames into residency, and skip post-write disk
                        // read-back when native cold backing is active with zero connected LCA_NET_V1 clients.
                        LcaResidencyManager.global().evictResidencyCacheOnly(this.worldId, chunkX, chunkZ);
                    } else {
                        installColdFrameIfResidencyActive(chunkX, chunkZ);
                    }
                    commitVramAfterSsdWrite(vram, writeToken, chunkX, chunkZ, isFullStatus);
                } catch (final Throwable t) {
                    vram.abortWrite(writeToken, this.worldId, chunkX, chunkZ, !ssdTouched);
                    throw t;
                }
            }
        );
    }

    @Override
    public void finishWrite(
        final int chunkX,
        final int chunkZ,
        final MoonriseRegionFileIO.RegionDataController.WriteData writeData
    ) throws IOException {
        if (writeData.result() == MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.DELETE) {
            final VramChunkTierCache vram = VramChunkTierCache.global();
            final long writeToken = vram.beginWrite(this.worldId, chunkX, chunkZ);
            boolean ssdTouched = false;
            try {
                ssdTouched = true;
                this.storage.removeChunk(chunkX, chunkZ);
                LcaResidencyManager.global().evictResidencyCacheOnly(worldId(), chunkX, chunkZ);
                vram.commitWrite(writeToken, this.worldId, chunkX, chunkZ, null, null);
            } catch (final Throwable t) {
                vram.abortWrite(writeToken, this.worldId, chunkX, chunkZ, !ssdTouched);
                throw t;
            }
            return;
        }
        writeData.write().run(null);
    }

    private void commitVramAfterSsdWrite(
        final VramChunkTierCache vram,
        final long writeToken,
        final int chunkX,
        final int chunkZ,
        final boolean isFullStatus
    ) {
        if (!isFullStatus || !this.isRegionVoxelStorage || !vram.isActive()) {
            vram.commitWrite(writeToken, this.worldId, chunkX, chunkZ, null, null);
            return;
        }
        try {
            final LcaRegionReader.RawChunkFrameWithDirectMeta paired = this.storage.readRawChunkFrameWithDirectMeta(
                chunkX,
                chunkZ,
                LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            if (paired != null && paired.frame() != null && paired.directMeta() != null) {
                vram.commitWrite(writeToken, this.worldId, chunkX, chunkZ, paired.frame(), paired.directMeta());
                return;
            }
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-VRAM S-004] Post-SSD read-back for VRAM populate failed for {} ({}, {}); evicting VRAM entry",
                this.worldId, chunkX, chunkZ, ex
            );
        }
        vram.commitWrite(writeToken, this.worldId, chunkX, chunkZ, null, null);
    }

    @Override
    public MoonriseRegionFileIO.RegionDataController.ReadData readData(
        final int chunkX,
        final int chunkZ
    ) throws IOException {
        hydrateFromColdStoreIfMissing(chunkX, chunkZ);
        if (isNativeColdBackingReadEligible()) {
            if (this.isRegionVoxelStorage) {
                final VramChunkTierCache.VramCachedChunk vramHit =
                    VramChunkTierCache.global().tryRead(this.worldId, chunkX, chunkZ);
                if (vramHit != null && isFrameDirectDeserializeReady(vramHit.frame())) {
                    return new MoonriseRegionFileIO.RegionDataController.ReadData(
                        MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.HAS_DATA,
                        new VramHitReadStream(vramHit),
                        null,
                        0
                    );
                }
            }
            final LcaRegionReader.DirectOffHeapChunkView directOffHeapView =
                this.storage.readDirectOffHeapChunkView(
                    chunkX,
                    chunkZ,
                    LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
                );
            if (directOffHeapView != null) {
                return new MoonriseRegionFileIO.RegionDataController.ReadData(
                    MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.HAS_DATA,
                    new DirectOffHeapViewReadStream(directOffHeapView),
                    null,
                    0
                );
            }
            final LcaRegionReader.DeferredChunkSlab deferred = this.storage.readDeferredChunkSlab(
                chunkX,
                chunkZ,
                LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            if (deferred == null) {
                return new MoonriseRegionFileIO.RegionDataController.ReadData(
                    MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.NO_DATA,
                    null,
                    null,
                    0
                );
            }
            return new MoonriseRegionFileIO.RegionDataController.ReadData(
                MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.HAS_DATA,
                new DeferredSlabReadStream(deferred),
                null,
                0
            );
        }
        final DataInputStream input = this.storage.getChunkDataInputStream(chunkX, chunkZ);
        if (input == null) {
            return new MoonriseRegionFileIO.RegionDataController.ReadData(
                MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.NO_DATA,
                null,
                null,
                0
            );
        }
        return new MoonriseRegionFileIO.RegionDataController.ReadData(
            MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.HAS_DATA,
            input,
            null,
            0
        );
    }

    @Override
    public @Nullable CompoundTag finishRead(
        final int chunkX,
        final int chunkZ,
        final MoonriseRegionFileIO.RegionDataController.ReadData readData
    ) throws IOException {
        if (readData.input() == null) {
            return null;
        }
        if (readData.input() instanceof VramHitReadStream vramStream) {
            final VramChunkTierCache.VramCachedChunk cached = vramStream.cached;
            if (shouldPopulateResidencyOnIo()) {
                if (isFullChunkStatus(cached.meta().statusName())) {
                    LcaResidencyManager.global().installBaseFrame(this.worldId, chunkX, chunkZ, cached.frame());
                } else {
                    LcaResidencyManager.global().evictResidencyCacheOnly(this.worldId, chunkX, chunkZ);
                }
            }
            return buildDirectLoadCompoundTag(chunkX, chunkZ, cached.frame(), cached.meta());
        }
        if (readData.input() instanceof DirectOffHeapViewReadStream offHeapStream) {
            LcaRegionReader.DirectOffHeapChunkView decodedView = null;
            final long bindStart = System.nanoTime();
            try {
                decodedView = offHeapStream.view.bind();
            } catch (final io.github.dailystruggle.anvil.CorruptRegionEntryException raceOrCorrupt) {
                LOGGER.warn(
                    "[GoldLeaf-LCA S-004] Direct off-heap view bind failed for {} ({}, {}); falling back to standard read",
                    this.worldId,
                    chunkX,
                    chunkZ,
                    raceOrCorrupt
                );
            }
            DIRECT_OFFHEAP_BIND_NANOS.addAndGet(System.nanoTime() - bindStart);
            if (decodedView != null && decodedView.directMeta() != null && isDirectViewDeserializeReady(decodedView)) {
                DIRECT_OFFHEAP_READ_CHUNKS.incrementAndGet();
                final LcaDecodedChunkMeta directMeta = decodedView.directMeta();
                if (shouldPopulateResidencyOnIo()) {
                    if (isFullChunkStatus(directMeta.statusName())) {
                        final RawChunkFrameSnapshot snap = decodedView.materializeSnapshot();
                        LcaResidencyManager.global().installBaseFrame(this.worldId, chunkX, chunkZ, snap);
                        if (this.isRegionVoxelStorage && VramChunkTierCache.global().isActive()) {
                            VramChunkTierCache.global().putCleanFrame(this.worldId, chunkX, chunkZ, snap, directMeta);
                        }
                    } else {
                        LcaResidencyManager.global().evictResidencyCacheOnly(this.worldId, chunkX, chunkZ);
                    }
                } else if (this.isRegionVoxelStorage
                    && isFullChunkStatus(directMeta.statusName())
                    && VramChunkTierCache.global().isActive()) {
                    VramChunkTierCache.global().putCleanFrame(
                        this.worldId, chunkX, chunkZ, decodedView.materializeSnapshot(), directMeta
                    );
                }
                return buildDirectOffHeapLoadCompoundTag(chunkX, chunkZ, decodedView, directMeta);
            }
            final LcaRegionReader.RawChunkFrameWithDirectMeta paired = this.storage.readRawChunkFrameWithDirectMeta(
                chunkX,
                chunkZ,
                LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            if (paired != null && paired.frame() != null && paired.directMeta() != null
                && isFrameDirectDeserializeReady(paired.frame())) {
                if (shouldPopulateResidencyOnIo()) {
                    if (isFullChunkStatus(paired.directMeta().statusName())) {
                        LcaResidencyManager.global().installBaseFrame(this.worldId, chunkX, chunkZ, paired.frame());
                    } else {
                        LcaResidencyManager.global().evictResidencyCacheOnly(this.worldId, chunkX, chunkZ);
                    }
                }
                return buildDirectLoadCompoundTag(chunkX, chunkZ, paired.frame(), paired.directMeta());
            }
            try (DataInputStream fallbackIn = this.storage.getChunkDataInputStream(chunkX, chunkZ)) {
                if (fallbackIn == null) {
                    return null;
                }
                final CompoundTag tag = FastNBTParser.nbtIoRead(fallbackIn);
                if (tag != null && shouldPopulateResidencyOnIo()) {
                    installOrEvictColdFrameForStatus(chunkX, chunkZ, tag);
                }
                return tag;
            }
        }
        if (readData.input() instanceof DeferredSlabReadStream deferredStream) {
            LcaRegionReader.RawChunkFrameWithDirectMeta paired;
            try {
                paired = deferredStream.slab.decodeToDirectMeta();
            } catch (final io.github.dailystruggle.anvil.CorruptRegionEntryException raceOrCorrupt) {
                LOGGER.warn(
                    "[GoldLeaf-LCA S-004] Deferred slab decode failed for {} ({}, {}); retrying direct read from storage",
                    this.worldId,
                    chunkX,
                    chunkZ,
                    raceOrCorrupt
                );
                paired = this.storage.readRawChunkFrameWithDirectMeta(
                    chunkX,
                    chunkZ,
                    LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
                );
            }
            if (paired != null) {
                final RawChunkFrameSnapshot frame = paired.frame();
                final LcaDecodedChunkMeta directMeta = paired.directMeta();
                if (frame != null && directMeta != null && isFrameDirectDeserializeReady(frame)) {
                    if (shouldPopulateResidencyOnIo()) {
                        if (isFullChunkStatus(directMeta.statusName())) {
                            LcaResidencyManager.global().installBaseFrame(this.worldId, chunkX, chunkZ, frame);
                        } else {
                            // Never cache incomplete ProtoChunk frames into residency; they would shadow promoted LevelChunks.
                            LcaResidencyManager.global().evictResidencyCacheOnly(this.worldId, chunkX, chunkZ);
                        }
                    }
                    return buildDirectLoadCompoundTag(chunkX, chunkZ, frame, directMeta);
                }
            }
            try (DataInputStream fallbackIn = this.storage.getChunkDataInputStream(chunkX, chunkZ)) {
                if (fallbackIn == null) {
                    return null;
                }
                final CompoundTag tag = FastNBTParser.nbtIoRead(fallbackIn);
                if (tag != null && shouldPopulateResidencyOnIo()) {
                    installOrEvictColdFrameForStatus(chunkX, chunkZ, tag);
                }
                return tag;
            }
        }
        if (readData.input() instanceof DirectMetaReadStream directStream) {
            return buildDirectLoadCompoundTag(chunkX, chunkZ, directStream.frame, directStream.directMeta);
        }
        final boolean alreadyInstalled = readData.input() instanceof PreInstalledFrameDataInputStream;
        try (DataInputStream input = readData.input()) {
            final CompoundTag tag = FastNBTParser.nbtIoRead(input);
            if (tag != null && !alreadyInstalled && shouldPopulateResidencyOnIo()) {
                installOrEvictColdFrameForStatus(chunkX, chunkZ, tag);
            }
            return tag;
        }
    }

    @Override
    public @Nullable CompoundTag read(final int chunkX, final int chunkZ) throws IOException {
        hydrateFromColdStoreIfMissing(chunkX, chunkZ);
        try (DataInputStream input = this.storage.getChunkDataInputStream(chunkX, chunkZ)) {
            if (input == null) {
                return null;
            }
            final CompoundTag tag = FastNBTParser.nbtIoRead(input);
            if (tag != null) {
                installOrEvictColdFrameForStatus(chunkX, chunkZ, tag);
            }
            return tag;
        }
    }

    private boolean isNativeColdBackingReadEligible() {
        if (!this.isRegionVoxelStorage
            || !ChunkResidencySpi.isActive()
            || DirectSectionSerializationSpi.get() == null) {
            return false;
        }
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return cfg != null && cfg.storage != null && cfg.storage.lcaNativeSectionBacking;
    }

    private static boolean isFrameDirectDeserializeReady(final RawChunkFrameSnapshot frame) {
        final DirectSectionSerializationSpi directSpi = DirectSectionSerializationSpi.get();
        if (directSpi == null || !directSpi.supportsDataVersion(frame.dataVersion())) {
            return false;
        }
        final int[] dictToRuntime = frame.dictIdToRuntimeId();
        if (dictToRuntime == null || dictToRuntime.length == 0) {
            return false;
        }
        for (final int runtimeId : dictToRuntime) {
            if (runtimeId < 0) {
                return false;
            }
        }
        return true;
    }

    private static final class PreInstalledFrameDataInputStream extends DataInputStream {
        PreInstalledFrameDataInputStream(final InputStream in) {
            super(in);
        }
    }

    private CompoundTag buildDirectLoadCompoundTag(
        final int chunkX,
        final int chunkZ,
        final RawChunkFrameSnapshot frame,
        final LcaDecodedChunkMeta meta
    ) throws IOException {
        final CompoundTag tag;
        if (meta.hasResidualNbt()) {
            try (DataInputStream residualIn = new DataInputStream(new ByteArrayInputStream(meta.residualNbtBytes()))) {
                final CompoundTag parsed = FastNBTParser.nbtIoRead(residualIn);
                tag = parsed != null ? parsed : new CompoundTag();
            }
        } else {
            tag = new CompoundTag();
        }
        tag.putInt("DataVersion", meta.dataVersion());
        tag.putInt("xPos", chunkX);
        tag.putInt("zPos", chunkZ);
        if (meta.statusName() != null && !meta.statusName().isEmpty()) {
            tag.putString("Status", meta.statusName());
        }
        tag.paper$setDirectLoadAttachment(new DirectLcaLoadPayload(
            frame,
            meta,
            this.storage,
            chunkX,
            chunkZ
        ));
        return tag;
    }

    private static final java.util.concurrent.atomic.AtomicLong DIRECT_OFFHEAP_READ_CHUNKS =
        new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong DIRECT_OFFHEAP_BIND_NANOS =
        new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong DIRECT_OFFHEAP_FAST_NBT_BYPASSED =
        new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong DIRECT_OFFHEAP_FAST_NBT_PARSED =
        new java.util.concurrent.atomic.AtomicLong();

    public static long directOffHeapReadChunks() {
        return DIRECT_OFFHEAP_READ_CHUNKS.get();
    }

    public static long directOffHeapBindNanos() {
        return DIRECT_OFFHEAP_BIND_NANOS.get();
    }

    public static long directOffHeapFastNbtBypassed() {
        return DIRECT_OFFHEAP_FAST_NBT_BYPASSED.get();
    }

    public static long directOffHeapFastNbtParsed() {
        return DIRECT_OFFHEAP_FAST_NBT_PARSED.get();
    }

    private static boolean isDirectViewDeserializeReady(final LcaRegionReader.DirectOffHeapChunkView view) {
        final DirectSectionSerializationSpi directSpi = DirectSectionSerializationSpi.get();
        return directSpi != null && directSpi.supportsDataVersion(view.dataVersion());
    }

    private CompoundTag buildDirectOffHeapLoadCompoundTag(
        final int chunkX,
        final int chunkZ,
        final LcaRegionReader.DirectOffHeapChunkView view,
        final LcaDecodedChunkMeta meta
    ) throws IOException {
        final CompoundTag tag;
        final byte[] residualBytes = meta.hasResidualNbt() ? meta.residualNbtBytes() : null;
        if (residualBytes != null && residualBytes.length > 4) {
            DIRECT_OFFHEAP_FAST_NBT_PARSED.incrementAndGet();
            try (DataInputStream residualIn = new DataInputStream(new ByteArrayInputStream(residualBytes))) {
                final CompoundTag parsed = FastNBTParser.nbtIoRead(residualIn);
                tag = parsed != null ? parsed : new CompoundTag();
            }
        } else {
            DIRECT_OFFHEAP_FAST_NBT_BYPASSED.incrementAndGet();
            tag = new CompoundTag();
        }
        tag.putInt("DataVersion", meta.dataVersion());
        tag.putInt("xPos", chunkX);
        tag.putInt("zPos", chunkZ);
        if (meta.statusName() != null && !meta.statusName().isEmpty()) {
            tag.putString("Status", meta.statusName());
        }
        tag.paper$setDirectLoadAttachment(new DirectOffHeapLcaLoadPayload(
            view,
            meta,
            this.storage,
            chunkX,
            chunkZ
        ));
        return tag;
    }

    private static final class DirectOffHeapViewReadStream extends DataInputStream {
        private static final InputStream EMPTY = InputStream.nullInputStream();
        final LcaRegionReader.DirectOffHeapChunkView view;

        DirectOffHeapViewReadStream(final LcaRegionReader.DirectOffHeapChunkView view) {
            super(EMPTY);
            this.view = view;
        }
    }

    private static final class VramHitReadStream extends DataInputStream {
        private static final InputStream EMPTY = InputStream.nullInputStream();
        final VramChunkTierCache.VramCachedChunk cached;

        VramHitReadStream(final VramChunkTierCache.VramCachedChunk cached) {
            super(EMPTY);
            this.cached = cached;
        }
    }

    record DirectOffHeapLcaLoadPayload(
        LcaRegionReader.DirectOffHeapChunkView view,
        LcaDecodedChunkMeta directMeta,
        LcaRegionFileStorage storage,
        int chunkX,
        int chunkZ
    ) {
    }

    private static final class DeferredSlabReadStream extends DataInputStream {
        private static final InputStream EMPTY = InputStream.nullInputStream();
        final LcaRegionReader.DeferredChunkSlab slab;

        DeferredSlabReadStream(final LcaRegionReader.DeferredChunkSlab slab) {
            super(EMPTY);
            this.slab = slab;
        }
    }

    private static final class DirectMetaReadStream extends DataInputStream {
        private static final InputStream EMPTY = InputStream.nullInputStream();
        final RawChunkFrameSnapshot frame;
        final LcaDecodedChunkMeta directMeta;

        DirectMetaReadStream(final RawChunkFrameSnapshot frame, final LcaDecodedChunkMeta directMeta) {
            super(EMPTY);
            this.frame = frame;
            this.directMeta = directMeta;
        }
    }

    record DirectLcaLoadPayload(
        RawChunkFrameSnapshot frame,
        LcaDecodedChunkMeta directMeta,
        LcaRegionFileStorage storage,
        int chunkX,
        int chunkZ
    ) {
    }

    @Override
    public void scanChunk(
        final int chunkX,
        final int chunkZ,
        final StreamTagVisitor scanner
    ) throws IOException {
        try (DataInputStream input = this.storage.getChunkDataInputStream(chunkX, chunkZ)) {
            if (input != null) {
                NbtIo.parse(input, scanner, NbtAccounter.unlimitedHeap());
            }
        }
    }

    @Override
    public void write(
        final int chunkX,
        final int chunkZ,
        final @Nullable CompoundTag compound
    ) throws IOException {
        if (SharedConstants.DEBUG_DONT_SAVE_WORLD) {
            return;
        }
        if (isRemotelyLeasedForWriteFence(chunkX, chunkZ)) {
            if (compound != null
                && compound.paper$getDirectLoadAttachment() instanceof LcaDirectSectionSerializer.DirectFreshLcaWritePayload freshPayload) {
                freshPayload.releaseResources();
            }
            this.fencedRemoteWritesSkipped.increment();
            return;
        }
        if (compound == null) {
            final VramChunkTierCache vram = VramChunkTierCache.global();
            final long writeToken = vram.beginWrite(this.worldId, chunkX, chunkZ);
            boolean ssdTouched = false;
            try {
                ssdTouched = true;
                this.storage.removeChunk(chunkX, chunkZ);
                LcaResidencyManager.global().evictResidencyCacheOnly(this.worldId, chunkX, chunkZ);
                vram.commitWrite(writeToken, this.worldId, chunkX, chunkZ, null, null);
            } catch (final Throwable t) {
                vram.abortWrite(writeToken, this.worldId, chunkX, chunkZ, !ssdTouched);
                throw t;
            }
            return;
        }
        if (compound.getBooleanOr(LcaRegionFileStorage.DIRECT_COW_COMMITTED_TAG, false)) {
            this.directCoWWriteBypasses.incrementAndGet();
            return;
        }
        final Object directAttachment = compound.paper$getDirectLoadAttachment();
        if (directAttachment instanceof LcaDirectSectionSerializer.DirectFreshLcaWritePayload freshPayload) {
            final VramChunkTierCache vram = VramChunkTierCache.global();
            final long writeToken = vram.beginWrite(this.worldId, chunkX, chunkZ);
            final boolean isFullStatus = isFullChunkStatus(freshPayload.statusName());
            boolean ssdTouched = false;
            try {
                syncPrioritizedDictionaryIfNeeded();
                captureCopyOnFirstEditBaselineBeforeWrite(chunkX, chunkZ);
                ssdTouched = true;
                this.storage.writeFreshChunkDirectOffHeap(
                    chunkX,
                    chunkZ,
                    freshPayload.dataVersion(),
                    freshPayload.lastUpdate(),
                    freshPayload.inhabitedTime(),
                    freshPayload.statusName(),
                    freshPayload.blockPalettes(),
                    freshPayload.offHeapLca(),
                    freshPayload.preEncodedLca(),
                    freshPayload.preEncodedFlatBytes(),
                    freshPayload.preEncodedFlatBits(),
                    freshPayload.preResolvedDictIds(),
                    freshPayload.precomputedOctreeMasks(),
                    freshPayload.hasPrecomputedOctreeMask(),
                    freshPayload.blockData(),
                    freshPayload.biomePalettes(),
                    freshPayload.preResolvedBiomeDictIds(),
                    freshPayload.biomeData(),
                    freshPayload.skyLights(),
                    freshPayload.blockLights(),
                    freshPayload.residualTail(),
                    freshPayload.onFlushComplete()
                );
                this.directCoWWriteBypasses.incrementAndGet();
                notifyDirtyRegionForColdSync(chunkX, chunkZ);
                if (!isFullStatus || !shouldPopulateResidencyOnIo()) {
                    LcaResidencyManager.global().evictResidencyCacheOnly(this.worldId, chunkX, chunkZ);
                } else {
                    installColdFrameIfResidencyActive(chunkX, chunkZ);
                }
                commitVramAfterSsdWrite(vram, writeToken, chunkX, chunkZ, isFullStatus);
                trackWrittenRegionForPageCacheEviction(chunkX, chunkZ);
            } catch (final Throwable t) {
                vram.abortWrite(writeToken, this.worldId, chunkX, chunkZ, !ssdTouched);
                freshPayload.releaseResources();
                throw t;
            }
            return;
        }
        final ByteArrayOutputStream rawOut = new ByteArrayOutputStream(8192);
        try (DataOutputStream dataOut = new DataOutputStream(rawOut)) {
            NbtIo.write(compound, dataOut);
        }
        final byte[] nbtBytes = rawOut.toByteArray();
        final boolean isFullStatus = isFullChunkStatus(compound.getStringOr("Status", ""));
        final VramChunkTierCache vram = VramChunkTierCache.global();
        final long writeToken = vram.beginWrite(this.worldId, chunkX, chunkZ);
        boolean ssdTouched = false;
        try {
            captureCopyOnFirstEditBaselineBeforeWrite(chunkX, chunkZ);
            ssdTouched = true;
            this.storage.writeChunkNbtBytes(chunkX, chunkZ, nbtBytes, 0, nbtBytes.length);
            notifyDirtyRegionForColdSync(chunkX, chunkZ);
            installOrEvictColdFrameForStatus(chunkX, chunkZ, compound);
            commitVramAfterSsdWrite(vram, writeToken, chunkX, chunkZ, isFullStatus);
            trackWrittenRegionForPageCacheEviction(chunkX, chunkZ);
        } catch (final Throwable t) {
            vram.abortWrite(writeToken, this.worldId, chunkX, chunkZ, !ssdTouched);
            throw t;
        }
    }

    private void trackWrittenRegionForPageCacheEviction(final int chunkX, final int chunkZ) {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg != null && cfg.nativeAccel != null && cfg.nativeAccel.pageCacheAdvisorEnabled
            && this.pendingPageCacheEvictions.size() < 256) {
            this.pendingPageCacheEvictions.add(regionFilePath(chunkX, chunkZ));
        }
    }

    private void syncPrioritizedDictionaryIfNeeded() {
        if (this.isRegionVoxelStorage && this.storage.storageKind() == 0) {
            final GoldLeafPrioritizedLcaDictionary dict = GoldLeafPrioritizedLcaDictionary.get();
            if (dict.version() != this.lastBoundPrioritizedDictVersion.get()) {
                synchronized (this.prioritizedDictSyncLock) {
                    final int curVer = this.lastBoundPrioritizedDictVersion.get();
                    if (dict.version() != curVer) {
                        this.lastBoundPrioritizedDictVersion.set(dict.syncTo(this.storage, curVer));
                    }
                }
            }
        }
    }

    public static boolean isFullChunkStatus(final @Nullable String statusName) {
        return "minecraft:full".equals(statusName) || "full".equals(statusName);
    }

    private void installOrEvictColdFrameForStatus(final int chunkX, final int chunkZ, final CompoundTag tag) {
        if (isFullChunkStatus(tag.getStringOr("Status", ""))) {
            installColdFrameIfResidencyActive(chunkX, chunkZ);
        } else {
            LcaResidencyManager.global().evictResidencyCacheOnly(this.worldId, chunkX, chunkZ);
        }
    }

    public static boolean hasActiveLcaNetSessions() {
        final dev.leafcraft.goldleaf.network.ChunkStreamInterceptor interceptor =
            dev.leafcraft.goldleaf.network.ChunkStreamInterceptor.get();
        return interceptor instanceof dev.leafcraft.goldleaf.network.LcaNetWireEngine engine
            && engine.activeSessionCount() > 0;
    }

    private static boolean shouldPopulateResidencyOnIo() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.storage == null || !cfg.storage.lcaNativeSectionBacking) {
            return true;
        }
        if (cfg.network == null || !cfg.network.lcaNetV1Enabled) {
            return false;
        }
        return hasActiveLcaNetSessions();
    }

    private void installColdFrameIfResidencyActive(final int chunkX, final int chunkZ) {
        if (!this.isRegionVoxelStorage || !ChunkResidencySpi.isActive()) {
            return;
        }
        try {
            this.postWriteResidencyReadBacks.incrementAndGet();
            final RawChunkFrameSnapshot frame = this.storage.readRawChunkFrame(
                chunkX,
                chunkZ,
                LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            if (frame != null) {
                LcaResidencyManager.global().installBaseFrame(this.worldId, chunkX, chunkZ, frame);
            }
        } catch (final IOException ex) {
            LOGGER.warn("Failed to install cold .lca base frame for {} ({}, {})", this.worldId, chunkX, chunkZ, ex);
        }
    }

    @Override
    public void flush() throws IOException {
        this.storage.flush();
        if (!this.pendingAuditFlushRegions.isEmpty()) {
            final dev.leafcraft.goldleaf.audit.GoldLeafAuditService audit =
                dev.leafcraft.goldleaf.audit.GoldLeafAuditService.global();
            final java.util.Iterator<Long> rit = this.pendingAuditFlushRegions.iterator();
            while (rit.hasNext()) {
                final long packed = rit.next();
                rit.remove();
                if (audit.isActive()) {
                    audit.notifyRegionSavedOffTick(this.worldId, (int) (packed >> 32), (int) packed);
                }
            }
        }
        if (!this.pendingPageCacheEvictions.isEmpty() && !TickThread.isTickThread() && this.pageCacheAdvisor.isActive()) {
            final java.util.Iterator<Path> it = this.pendingPageCacheEvictions.iterator();
            while (it.hasNext()) {
                final Path regionPath = it.next();
                it.remove();
                this.pageCacheAdvisor.adviseEvictedRegion(regionPath);
            }
        }
    }

    @Override
    public @Nullable RawChunkFrameSnapshot readRawChunkFrame(
        final int chunkX,
        final int chunkZ,
        final Function<String, Integer> runtimeStateLookup
    ) throws IOException {
        hydrateFromColdStoreIfMissing(chunkX, chunkZ);
        return this.storage.readRawChunkFrame(chunkX, chunkZ, runtimeStateLookup);
    }

    @Override
    public byte @Nullable [] commitAndGetSplicedChunkFrameCoW(
        final int chunkX,
        final int chunkZ,
        final byte[] coldChunkFrame,
        final int dirtySectionMask,
        final IntFunction<int[]> dirtySectionVoxels,
        final byte @Nullable [] updatedResidualNbtOrNull
    ) throws IOException {
        if (isRemotelyLeasedForWriteFence(chunkX, chunkZ)) {
            this.fencedRemoteWritesSkipped.increment();
            return null;
        }
        final VramChunkTierCache vram = VramChunkTierCache.global();
        final long writeToken = vram.beginWrite(this.worldId, chunkX, chunkZ);
        boolean ssdTouched = false;
        try {
            captureCopyOnFirstEditBaselineBeforeWrite(chunkX, chunkZ);
            ssdTouched = true;
            final byte[] result = this.storage.commitAndGetSplicedChunkFrameCoW(
                chunkX,
                chunkZ,
                coldChunkFrame,
                dirtySectionMask,
                dirtySectionVoxels,
                updatedResidualNbtOrNull
            );
            if (result != null) {
                notifyDirtyRegionForColdSync(chunkX, chunkZ);
                commitVramAfterSsdWrite(vram, writeToken, chunkX, chunkZ, true);
            } else {
                vram.abortWrite(writeToken, this.worldId, chunkX, chunkZ, true);
            }
            return result;
        } catch (final Throwable t) {
            vram.abortWrite(writeToken, this.worldId, chunkX, chunkZ, !ssdTouched);
            throw t;
        }
    }

    public byte @Nullable [] commitAndGetSplicedChunkFrameCoW(
        final int chunkX,
        final int chunkZ,
        final byte[] coldChunkFrame,
        final int dirtySectionMask,
        final IntFunction<int[]> dirtySectionVoxels,
        final @Nullable IntFunction<byte[]> updatedSectionSkyLight,
        final @Nullable IntFunction<byte[]> updatedSectionBlockLight,
        final byte @Nullable [] updatedResidualNbtOrNull
    ) throws IOException {
        if (isRemotelyLeasedForWriteFence(chunkX, chunkZ)) {
            this.fencedRemoteWritesSkipped.increment();
            return null;
        }
        final VramChunkTierCache vram = VramChunkTierCache.global();
        final long writeToken = vram.beginWrite(this.worldId, chunkX, chunkZ);
        boolean ssdTouched = false;
        try {
            captureCopyOnFirstEditBaselineBeforeWrite(chunkX, chunkZ);
            ssdTouched = true;
            final byte[] result = this.storage.commitAndGetSplicedChunkFrameCoW(
                chunkX,
                chunkZ,
                coldChunkFrame,
                dirtySectionMask,
                dirtySectionVoxels,
                updatedSectionSkyLight,
                updatedSectionBlockLight,
                updatedResidualNbtOrNull
            );
            if (result != null) {
                notifyDirtyRegionForColdSync(chunkX, chunkZ);
                commitVramAfterSsdWrite(vram, writeToken, chunkX, chunkZ, true);
            } else {
                vram.abortWrite(writeToken, this.worldId, chunkX, chunkZ, true);
            }
            return result;
        } catch (final Throwable t) {
            vram.abortWrite(writeToken, this.worldId, chunkX, chunkZ, !ssdTouched);
            throw t;
        }
    }

    /**
     * Applies an inbound owner chunk delta ({@code 0x10}/{@code 0x1A}) to the local overlap
     * {@code .lca} region off-tick without marking this shard as an authoritative cold-store
     * writer ({@code S-004}, {@code S-005}).
     */
    public void applyInboundOverlapChunkDelta(
        final int chunkX,
        final int chunkZ,
        final CompoundTag chunkTag
    ) throws IOException {
        Objects.requireNonNull(chunkTag, "chunkTag");
        final ByteArrayOutputStream rawOut = new ByteArrayOutputStream(4096);
        try (DataOutputStream dataOut = new DataOutputStream(rawOut)) {
            NbtIo.write(chunkTag, dataOut);
        }
        final byte[] nbtBytes = rawOut.toByteArray();
        applyInboundOverlapChunkDeltaBytes(chunkX, chunkZ, nbtBytes);
    }

    /**
     * Applies raw Mojang binary NBT bytes from an inbound {@code 0x1A} peer chunk delta to the
     * local overlap {@code .lca} region off-tick without marking this shard as an authoritative
     * cold-store writer ({@code S-004}, {@code S-005}).
     */
    public void applyInboundOverlapChunkDeltaBytes(
        final int chunkX,
        final int chunkZ,
        final byte[] rawNbtBytes
    ) throws IOException {
        Objects.requireNonNull(rawNbtBytes, "rawNbtBytes");
        if (rawNbtBytes.length == 0 || this.closed.get()) {
            return;
        }
        final VramChunkTierCache vram = VramChunkTierCache.global();
        final long writeToken = vram.beginWrite(this.worldId, chunkX, chunkZ);
        boolean ssdTouched = false;
        try {
            ssdTouched = true;
            this.storage.writeChunkNbtBytes(chunkX, chunkZ, rawNbtBytes, 0, rawNbtBytes.length);
            this.overlapDeltasApplied.increment();
            vram.commitWrite(writeToken, this.worldId, chunkX, chunkZ, null, null);
        } catch (final Throwable t) {
            vram.abortWrite(writeToken, this.worldId, chunkX, chunkZ, !ssdTouched);
            throw t;
        }
    }

    /**
     * Reads a single chunk as raw uncompressed Mojang binary NBT bytes directly from {@code .lca}
     * storage without regionizer hydration ({@code goldleaf-ADR-005}, {@code S-005}). Must be
     * called strictly off tick threads.
     */
    public byte @Nullable [] readChunkNbtPayload(final int chunkX, final int chunkZ) throws IOException {
        if (this.closed.get() || !this.storage.doesChunkExist(chunkX, chunkZ)) {
            return null;
        }
        try (DataInputStream in = this.storage.getChunkDataInputStream(chunkX, chunkZ)) {
            if (in == null) {
                return null;
            }
            final byte[] bytes = in.readAllBytes();
            return bytes.length > 0 ? bytes : null;
        }
    }

    /**
     * Reads all occupied chunks in the specified 32x32 {@code .lca} region as raw Mojang binary
     * NBT payloads indexed by {@code (localZ << 5) | localX} ({@code 0..1023}) for peer-first
     * {@code 0x19}/{@code 0x1A} delta sync. Must be called strictly off-tick ({@code S-005}).
     */
    public Map<Integer, byte[]> readRegionChunkNbtPayloads(
        final int regionX,
        final int regionZ
    ) throws IOException {
        if (this.closed.get()) {
            return Map.of();
        }
        final int baseChunkX = regionX << 5;
        final int baseChunkZ = regionZ << 5;
        final Map<Integer, byte[]> payloads = new HashMap<>();
        for (int localZ = 0; localZ < 32; localZ++) {
            final int chunkZ = baseChunkZ + localZ;
            for (int localX = 0; localX < 32; localX++) {
                final int chunkX = baseChunkX + localX;
                if (!this.storage.doesChunkExist(chunkX, chunkZ)) {
                    continue;
                }
                try (DataInputStream in = this.storage.getChunkDataInputStream(chunkX, chunkZ)) {
                    if (in != null) {
                        final byte[] bytes = in.readAllBytes();
                        if (bytes.length > 0) {
                            payloads.put((localZ << 5) | localX, bytes);
                        }
                    }
                }
            }
        }
        return payloads;
    }

    public long overlapDeltasApplied() {
        return this.overlapDeltasApplied.sum();
    }

    public boolean isClosed() {
        return this.closed.get();
    }

    @Override
    public void close() throws IOException {
        this.closed.set(true);
        final GoldLeafShardEngine engine = ShardingBootstrapRegistrar.getActiveEngine();
        if (engine != null && !this.subscribedRemoteRegions.isEmpty()) {
            for (final long regionKey : this.subscribedRemoteRegions) {
                engine.unsubscribeFromRegion(
                    this.worldId,
                    CoordinateUtils.getChunkX(regionKey),
                    CoordinateUtils.getChunkZ(regionKey)
                );
            }
        }
        this.subscribedRemoteRegions.clear();
        if (this.isRegionVoxelStorage) {
            LcaResidencyManager.global().unregisterStorageProvider(this.worldId, this);
            VramChunkTierCache.global().invalidateWorld(this.worldId);
        }
        this.storage.close();
    }
}
