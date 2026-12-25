package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.audit.GoldLeafWorldHistoryService;
import io.github.dailystruggle.anvil.CorruptRegionEntryException;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.EpochSnapshot;
import io.papermc.paper.spi.PaperChunkDataReadSpi;
import io.papermc.paper.spi.PaperChunkDataReadSpi.ChunkNbtData;
import io.papermc.paper.spi.PaperChunkDataReadSpi.ReadSource;
import io.papermc.paper.spi.PaperChunkDataReadSpi.RegionCoord;
import io.papermc.paper.spi.PaperChunkDataReadSpi.RegionNbtSnapshot;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 GoldLeaf implementation of {@link PaperChunkDataReadSpi.Provider}
 * ({@code goldleaf-ADR-005}, {@code goldleaf-ADR-044} §8.1, {@code S-002}, {@code S-005}).
 *
 * <p>Serves raw uncompressed Mojang chunk NBT bytes directly from {@link LcaRegionStorageProvider}
 * on dedicated off-tick daemon I/O threads with zero regionizer activation, zero chunk tickets,
 * and zero Zlib re-compression.</p>
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-044, anvil-api-ADR-007
 * @trace S-002, S-004, S-005
 */
public final class GoldLeafChunkDataReadService implements PaperChunkDataReadSpi.Provider {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafChunkDataReadService.class);
    private static final Pattern REGION_FILE_PATTERN = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.(?:lca|mca)$");
    private static final AtomicInteger IO_THREAD_SEQ = new AtomicInteger(1);

    private static final Executor DEFAULT_IO_EXECUTOR = Executors.newCachedThreadPool(r -> {
        final Thread t = new Thread(r, "GoldLeaf-ChunkDataRead-IO-" + IO_THREAD_SEQ.getAndIncrement());
        t.setDaemon(true);
        return t;
    });

    private static final GoldLeafChunkDataReadService GLOBAL =
        new GoldLeafChunkDataReadService(
            GoldLeafChunkDataReadService::resolveProviderForWorld,
            folder -> LcaResidencyManager.global().findWorldIdForRegionFolder(folder),
            DEFAULT_IO_EXECUTOR,
            GoldLeafPitrService::global,
            GoldLeafCrossPlaneRecoveryService::global
        );

    private final Function<String, @Nullable LcaRegionStorageProvider> providerResolver;
    private final Function<Path, @Nullable String> regionFolderResolver;
    private final Executor ioExecutor;
    private final Supplier<@Nullable GoldLeafPitrService> pitrSupplier;
    private final Supplier<@Nullable GoldLeafCrossPlaneRecoveryService> recoverySupplier;

    public GoldLeafChunkDataReadService(
        final Function<String, @Nullable LcaRegionStorageProvider> providerResolver,
        final Executor ioExecutor
    ) {
        this(
            providerResolver,
            folder -> LcaResidencyManager.global().findWorldIdForRegionFolder(folder),
            ioExecutor,
            GoldLeafPitrService::global,
            GoldLeafCrossPlaneRecoveryService::global
        );
    }

    public GoldLeafChunkDataReadService(
        final Function<String, @Nullable LcaRegionStorageProvider> providerResolver,
        final Function<Path, @Nullable String> regionFolderResolver,
        final Executor ioExecutor
    ) {
        this(
            providerResolver,
            regionFolderResolver,
            ioExecutor,
            GoldLeafPitrService::global,
            GoldLeafCrossPlaneRecoveryService::global
        );
    }

    public GoldLeafChunkDataReadService(
        final Function<String, @Nullable LcaRegionStorageProvider> providerResolver,
        final Function<Path, @Nullable String> regionFolderResolver,
        final Executor ioExecutor,
        final Supplier<@Nullable GoldLeafPitrService> pitrSupplier
    ) {
        this(
            providerResolver,
            regionFolderResolver,
            ioExecutor,
            pitrSupplier,
            GoldLeafCrossPlaneRecoveryService::global
        );
    }

    public GoldLeafChunkDataReadService(
        final Function<String, @Nullable LcaRegionStorageProvider> providerResolver,
        final Function<Path, @Nullable String> regionFolderResolver,
        final Executor ioExecutor,
        final Supplier<@Nullable GoldLeafPitrService> pitrSupplier,
        final Supplier<@Nullable GoldLeafCrossPlaneRecoveryService> recoverySupplier
    ) {
        this.providerResolver = Objects.requireNonNull(providerResolver, "providerResolver");
        this.regionFolderResolver = Objects.requireNonNull(regionFolderResolver, "regionFolderResolver");
        this.ioExecutor = Objects.requireNonNull(ioExecutor, "ioExecutor");
        this.pitrSupplier = Objects.requireNonNull(pitrSupplier, "pitrSupplier");
        this.recoverySupplier = Objects.requireNonNull(recoverySupplier, "recoverySupplier");
    }

    public static GoldLeafChunkDataReadService global() {
        return GLOBAL;
    }

    static @Nullable LcaRegionStorageProvider resolveProviderForWorld(final String worldName) {
        if (worldName == null || worldName.isBlank()) {
            return null;
        }
        final LcaResidencyManager mgr = LcaResidencyManager.global();
        final LcaRegionStorageProvider direct = mgr.getStorageProvider(worldName);
        if (direct != null) {
            return direct;
        }
        final MinecraftServer server = MinecraftServer.getServer();
        if (server != null) {
            for (final ServerLevel level : server.getAllLevels()) {
                if (level == null) {
                    continue;
                }
                final String dimId = level.dimension().identifier().toString();
                if (worldName.equals(level.getWorld().getName()) || worldName.equals(dimId)) {
                    final LcaRegionStorageProvider byDim = mgr.getStorageProvider(dimId);
                    if (byDim != null) {
                        return byDim;
                    }
                    final LcaRegionStorageProvider byBukkit = mgr.getStorageProvider(level.getWorld().getName());
                    if (byBukkit != null) {
                        return byBukkit;
                    }
                }
            }
        }
        if ("world".equals(worldName) || "overworld".equals(worldName)) {
            return mgr.getStorageProvider(LcaResidencyManager.DEFAULT_WORLD_ID);
        }
        if ("world_nether".equals(worldName) || "the_nether".equals(worldName)) {
            return mgr.getStorageProvider("minecraft:the_nether");
        }
        if ("world_the_end".equals(worldName) || "the_end".equals(worldName)) {
            return mgr.getStorageProvider("minecraft:the_end");
        }
        return null;
    }

    @Override
    public CompletableFuture<Optional<ChunkNbtData>> readChunkNbtAsync(
        final String worldName,
        final int chunkX,
        final int chunkZ
    ) {
        Objects.requireNonNull(worldName, "worldName");
        return CompletableFuture.supplyAsync(() -> {
            final LcaRegionStorageProvider provider = this.providerResolver.apply(worldName);
            if (provider == null || provider.isClosed()) {
                return Optional.empty();
            }
            try {
                final byte[] payload = provider.readChunkNbtPayload(chunkX, chunkZ);
                if (payload == null || payload.length == 0) {
                    return Optional.empty();
                }
                return Optional.of(new ChunkNbtData(worldName, chunkX, chunkZ, ReadSource.COLD_DISK, payload));
            } catch (final CorruptRegionEntryException corruptEx) {
                final GoldLeafCrossPlaneRecoveryService recovery = this.recoverySupplier.get();
                if (recovery != null && recovery.isEnabled()) {
                    try {
                        final String worldId = GoldLeafWorldHistoryService.normalizeWorldId(worldName);
                        final int minSectionY =
                            ("minecraft:the_nether".equals(worldId) || "minecraft:the_end".equals(worldId)) ? 0 : -4;
                        final int sectionCount = minSectionY == 0 ? 16 : 24;
                        final byte[][] encodedRef = new byte[1][];
                        final GoldLeafCrossPlaneRecoveryService.LiveChunkRecoveryOutcome outcome =
                            recovery.recoverCorruptLcaChunkOffTick(
                                worldId, chunkX, chunkZ, minSectionY, sectionCount,
                                healedSections -> {
                                    final byte[] nbt = encodeRecoveredChunkNbt(
                                        worldId, chunkX, chunkZ, minSectionY, healedSections
                                    );
                                    encodedRef[0] = nbt;
                                    provider.applyInboundOverlapChunkDeltaBytes(chunkX, chunkZ, nbt);
                                }
                            );
                        if (outcome.readable() && outcome.sectionsYzx() != null) {
                            final byte[] healedNbt = encodedRef[0] != null
                                ? encodedRef[0]
                                : encodeRecoveredChunkNbt(
                                    worldId, chunkX, chunkZ, minSectionY, outcome.sectionsYzx()
                                );
                            return Optional.of(new ChunkNbtData(
                                worldName, chunkX, chunkZ, ReadSource.COLD_DISK, healedNbt
                            ));
                        }
                    } catch (final IOException recoveryEx) {
                        corruptEx.addSuppressed(recoveryEx);
                    }
                }
                throw new UncheckedIOException("Failed reading non-hydrating chunk NBT (" + chunkX + "," + chunkZ + ")", corruptEx);
            } catch (final IOException ex) {
                throw new UncheckedIOException("Failed reading non-hydrating chunk NBT (" + chunkX + "," + chunkZ + ")", ex);
            }
        }, this.ioExecutor);
    }

    @Override
    public CompletableFuture<Optional<ChunkNbtData>> readChunkNbtAtAsync(
        final String worldName,
        final int chunkX,
        final int chunkZ,
        final long targetWallTimeMillis
    ) {
        Objects.requireNonNull(worldName, "worldName");
        return CompletableFuture.supplyAsync(() -> {
            final GoldLeafPitrService pitr = this.pitrSupplier.get();
            if (pitr == null || !pitr.isActive()) {
                return Optional.empty();
            }
            final String worldId = GoldLeafWorldHistoryService.normalizeWorldId(worldName);
            long pinnedEpochId = -1L;
            try {
                final EpochSnapshot snap = pitr.resolveSnapshotAtOrBefore(targetWallTimeMillis);
                if (snap == null) {
                    return Optional.empty();
                }
                pitr.pinEpoch(snap.epochId());
                pinnedEpochId = snap.epochId();
                final int[][] sections = pitr.checkoutChunkVoxelsResolved(worldId, chunkX, chunkZ, snap, -4);
                if (sections == null) {
                    return Optional.empty();
                }
                final int rx = Math.floorDiv(chunkX, 32);
                final int rz = Math.floorDiv(chunkZ, 32);
                final int localIdx = ((chunkZ & 31) << 5) | (chunkX & 31);
                final Map<String, byte[]> blockEntities = pitr.checkoutLayerNbt(
                    LcpArchiveFormat.LAYER_BLOCK_ENTITY_TICK, worldId, rx, rz, localIdx, snap
                );
                final Map<String, byte[]> entities = pitr.checkoutLayerNbt(
                    LcpArchiveFormat.LAYER_ENTITY_POI, worldId, rx, rz, localIdx, snap
                );
                final byte[] payload = encodeHistoricalChunkNbt(
                    worldId, chunkX, chunkZ, snap, sections, blockEntities, entities
                );
                return Optional.of(new ChunkNbtData(
                    worldName, chunkX, chunkZ, ReadSource.HISTORICAL_ARCHIVE, payload
                ));
            } catch (final IOException ex) {
                throw new UncheckedIOException(
                    "Failed reconstructing historical chunk NBT (" + chunkX + "," + chunkZ + ") at "
                        + targetWallTimeMillis,
                    ex
                );
            } finally {
                if (pinnedEpochId > 0L) {
                    pitr.unpinEpoch(pinnedEpochId);
                }
            }
        }, this.ioExecutor);
    }

    private static byte[] encodeHistoricalChunkNbt(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final EpochSnapshot snap,
        final int[][] sections,
        final @Nullable Map<String, byte[]> blockEntities,
        final @Nullable Map<String, byte[]> entities
    ) throws IOException {
        final int minSectionY = ("minecraft:the_nether".equals(worldId) || "minecraft:the_end".equals(worldId)) ? 0 : -4;
        final CompoundTag root = new CompoundTag();
        root.putInt("xPos", chunkX);
        root.putInt("zPos", chunkZ);
        root.putInt("yPos", minSectionY);
        root.putString("Status", "minecraft:full");
        root.putLong("GoldLeafEpochId", snap.epochId());
        root.putLong("GoldLeafEpochWallTimeMs", snap.wallTimeMillis());

        final ListTag sectionList = new ListTag();
        for (int s = 0; s < sections.length; s++) {
            final int[] voxels = sections[s];
            final CompoundTag secTag = new CompoundTag();
            secTag.putByte("Y", (byte) (minSectionY + s));
            secTag.put("block_states", encodeBlockStatesCompound(voxels));
            sectionList.add(secTag);
        }
        root.put("sections", sectionList);

        final ListTag beList = new ListTag();
        appendDecodedNbtTags(blockEntities, beList, "block_entities");
        root.put("block_entities", beList);

        final ListTag entityList = new ListTag();
        appendDecodedNbtTags(entities, entityList, "entities");
        root.put("entities", entityList);

        final ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            NbtIo.write(root, dos);
        }
        return baos.toByteArray();
    }

    private static byte[] encodeRecoveredChunkNbt(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final int minSectionY,
        final int[][] sections
    ) throws IOException {
        final CompoundTag root = new CompoundTag();
        root.putInt("xPos", chunkX);
        root.putInt("zPos", chunkZ);
        root.putInt("yPos", minSectionY);
        root.putString("Status", "minecraft:full");
        final ListTag sectionList = new ListTag();
        for (int s = 0; s < sections.length; s++) {
            final CompoundTag secTag = new CompoundTag();
            secTag.putByte("Y", (byte) (minSectionY + s));
            secTag.put("block_states", encodeBlockStatesCompound(sections[s]));
            sectionList.add(secTag);
        }
        root.put("sections", sectionList);
        root.put("block_entities", new ListTag());
        root.put("entities", new ListTag());
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            NbtIo.write(root, dos);
        }
        return baos.toByteArray();
    }

    private static CompoundTag encodeBlockStatesCompound(final int @Nullable [] voxels) {
        final CompoundTag blockStates = new CompoundTag();
        final ListTag palette = new ListTag();
        if (voxels == null || voxels.length < 4096) {
            palette.add(buildPaletteEntry(0));
            blockStates.put("palette", palette);
            return blockStates;
        }
        final Map<Integer, Integer> stateToPaletteIdx = new HashMap<>();
        final int[] mapped = new int[4096];
        for (int i = 0; i < 4096; i++) {
            final int stateId = voxels[i];
            Integer idx = stateToPaletteIdx.get(stateId);
            if (idx == null) {
                idx = stateToPaletteIdx.size();
                stateToPaletteIdx.put(stateId, idx);
                palette.add(buildPaletteEntry(stateId));
            }
            mapped[i] = idx;
        }
        blockStates.put("palette", palette);
        final int paletteSize = stateToPaletteIdx.size();
        if (paletteSize > 1) {
            final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(paletteSize - 1));
            final int valuesPerLong = 64 / bits;
            final int longCount = (4096 + valuesPerLong - 1) / valuesPerLong;
            final long[] data = new long[longCount];
            for (int i = 0; i < 4096; i++) {
                final int longIdx = i / valuesPerLong;
                final int bitOffset = (i % valuesPerLong) * bits;
                data[longIdx] |= ((long) mapped[i]) << bitOffset;
            }
            blockStates.putLongArray("data", data);
        }
        return blockStates;
    }

    private static CompoundTag buildPaletteEntry(final int stateId) {
        final String spec = GoldLeafWorldHistoryService.decodeBlockStateSpec(stateId);
        final CompoundTag entry = new CompoundTag();
        final int bracket = spec.indexOf('[');
        if (bracket < 0 || !spec.endsWith("]")) {
            entry.putString("Name", spec);
            return entry;
        }
        entry.putString("Name", spec.substring(0, bracket));
        final String propsStr = spec.substring(bracket + 1, spec.length() - 1);
        if (!propsStr.isEmpty()) {
            final CompoundTag props = new CompoundTag();
            for (final String pair : propsStr.split(",")) {
                final int eq = pair.indexOf('=');
                if (eq > 0 && eq < pair.length() - 1) {
                    props.putString(pair.substring(0, eq), pair.substring(eq + 1));
                }
            }
            entry.put("Properties", props);
        }
        return entry;
    }

    private static void appendDecodedNbtTags(
        final @Nullable Map<String, byte[]> encodedTags,
        final ListTag target,
        final String layerLabel
    ) {
        if (encodedTags == null || encodedTags.isEmpty()) {
            return;
        }
        for (final Map.Entry<String, byte[]> entry : encodedTags.entrySet()) {
            final byte[] raw = entry.getValue();
            if (raw == null || raw.length == 0) {
                continue;
            }
            try {
                final CompoundTag tag = NbtIo.read(
                    new DataInputStream(new ByteArrayInputStream(raw)),
                    NbtAccounter.unlimitedHeap()
                );
                if (tag != null) {
                    target.add(tag);
                }
            } catch (final IOException | RuntimeException ex) {
                LOGGER.warn(
                    "[GoldLeaf-ChunkRead S-004] Failed decoding historical {} entry '{}'",
                    layerLabel, entry.getKey(), ex
                );
            }
        }
    }

    @Override
    public CompletableFuture<RegionNbtSnapshot> readRegionNbtAsync(
        final String worldName,
        final int regionX,
        final int regionZ
    ) {
        Objects.requireNonNull(worldName, "worldName");
        return CompletableFuture.supplyAsync(() -> {
            final LcaRegionStorageProvider provider = this.providerResolver.apply(worldName);
            if (provider == null || provider.isClosed()) {
                return new RegionNbtSnapshot(worldName, regionX, regionZ, Map.of());
            }
            try {
                final Map<Integer, byte[]> payloads = provider.readRegionChunkNbtPayloads(regionX, regionZ);
                return new RegionNbtSnapshot(worldName, regionX, regionZ, payloads);
            } catch (final IOException ex) {
                throw new UncheckedIOException("Failed reading region NBT (" + regionX + "," + regionZ + ")", ex);
            }
        }, this.ioExecutor);
    }

    @Override
    public CompletableFuture<List<RegionCoord>> listPopulatedRegionsAsync(final String worldName) {
        Objects.requireNonNull(worldName, "worldName");
        return CompletableFuture.supplyAsync(() -> {
            final LcaRegionStorageProvider provider = this.providerResolver.apply(worldName);
            if (provider == null || provider.isClosed()) {
                return List.of();
            }
            return scanRegionFolder(provider.folder());
        }, this.ioExecutor);
    }

    @Override
    public Optional<String> resolveWorldNameForRegionFolder(final Path regionFolder) {
        if (regionFolder == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(this.regionFolderResolver.apply(regionFolder));
    }

    public static List<RegionCoord> scanRegionFolder(final @Nullable Path folder) {
        if (folder == null || !Files.isDirectory(folder)) {
            return List.of();
        }
        final Set<RegionCoord> coords = new HashSet<>();
        try (Stream<Path> stream = Files.list(folder)) {
            stream.forEach(path -> {
                final Path fileName = path.getFileName();
                if (fileName == null) {
                    return;
                }
                final Matcher m = REGION_FILE_PATTERN.matcher(fileName.toString());
                if (m.matches()) {
                    coords.add(new RegionCoord(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))));
                }
            });
        } catch (final IOException ex) {
            throw new UncheckedIOException("Failed listing region directory " + folder, ex);
        }
        final List<RegionCoord> sorted = new ArrayList<>(coords);
        sorted.sort(Comparator.comparingInt(RegionCoord::regionX).thenComparingInt(RegionCoord::regionZ));
        return List.copyOf(sorted);
    }
}
