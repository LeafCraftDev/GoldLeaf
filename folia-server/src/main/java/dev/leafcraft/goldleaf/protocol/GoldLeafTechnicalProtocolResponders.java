package dev.leafcraft.goldleaf.protocol;

import ca.spottedleaf.moonrise.common.util.TickThread;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BeehiveBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 Folia-region-safe NMS responders for {@code Servux}, {@code Jade}, and {@code Syncmatica}
 * ({@code goldleaf-ADR-010}).
 *
 * <p>All world and entity lookups execute strictly on the player's owning Folia region thread and
 * inspect only already-loaded chunks owned by the current tick thread ({@code F-001}..{@code F-003},
 * {@code S-005}). Syncmatica placement metadata persistence runs asynchronously off tick threads
 * ({@code S-005}) with strict filename, size, and quota caps ({@code S-004}, {@code ADR-102}).</p>
 *
 * @governedBy goldleaf-ADR-010, ADR-102
 * @trace REQ-RTP-S-002, REQ-RTP-S-004, REQ-RTP-S-005
 */
public final class GoldLeafTechnicalProtocolResponders {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafTechnicalProtocolResponders.class);

    private static final int MAX_REGION_SCAN_RADIUS_CHUNKS = 16;
    private static final int MAX_STRUCTURES_PER_RESPONSE = 256;
    private static final int MAX_PIECES_PER_STRUCTURE = 64;
    private static final double MAX_JADE_INSPECT_DISTANCE_SQ = 64.0; // 8.0 blocks
    private static final int MAX_SYNCMATICA_PLACEMENTS = 512;

    private static final GoldLeafTechnicalProtocolResponders GLOBAL =
        new GoldLeafTechnicalProtocolResponders(null);

    public record SyncmaticaPlacementRecord(
        UUID placementId,
        UUID ownerId,
        String name,
        int fileBytes,
        long updatedAtEpochMillis
    ) {
    }

    private final ConcurrentHashMap<UUID, SyncmaticaPlacementRecord> syncmaticaPlacements = new ConcurrentHashMap<>();
    private final @Nullable Path explicitStorageDir;
    private final ExecutorService syncmaticaIoExecutor;

    private GoldLeafTechnicalProtocolResponders(final @Nullable Path explicitStorageDir) {
        this.explicitStorageDir = explicitStorageDir;
        this.syncmaticaIoExecutor = Executors.newSingleThreadExecutor(runnable -> {
            final Thread t = new Thread(runnable, "GoldLeaf-Syncmatica-IO");
            t.setDaemon(true);
            return t;
        });
    }

    public static GoldLeafTechnicalProtocolResponders global() {
        return GLOBAL;
    }

    static GoldLeafTechnicalProtocolResponders createForTesting(final Path storageDir) {
        return new GoldLeafTechnicalProtocolResponders(Objects.requireNonNull(storageDir, "storageDir"));
    }

    public void installIntoBuiltInHandlers() {
        BuiltInTechnicalProtocolHandlers.setServuxResponder(this::respondServux);
        BuiltInTechnicalProtocolHandlers.setServuxNbtResponder(this::respondServuxNbt);
        BuiltInTechnicalProtocolHandlers.setSyncmaticaResponder(this::respondSyncmatica);
        BuiltInTechnicalProtocolHandlers.setJadeResponder(this::respondJade);
    }

    // ---- Servux (loaded-chunk structure bounding boxes, zero cross-region sync loads) ----

    public byte @Nullable [] respondServux(
        final UUID playerId,
        final TechnicalProtocolCodecs.ServuxStructureQuery query
    ) {
        final ServerPlayer player = resolvePlayer(playerId);
        if (player == null) {
            return null;
        }
        final ServerLevel level = player.level();
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int configMax = (cfg != null && cfg.protocols != null)
            ? Math.max(1, cfg.protocols.servuxMaxStructureRadius)
            : 128;
        final int effectiveRadius = Math.max(1, Math.min(Math.min(query.radiusChunks(), configMax), MAX_REGION_SCAN_RADIUS_CHUNKS));
        final List<TechnicalProtocolCodecs.ServuxStructureEntry> entries = collectLoadedRegionStructures(
            level,
            query.centerChunkX(),
            query.centerChunkZ(),
            effectiveRadius
        );
        return TechnicalProtocolCodecs.encodeServuxStructureResponse(
            new TechnicalProtocolCodecs.ServuxStructureResponse(
                query.protocolVersion(),
                query.centerChunkX(),
                query.centerChunkZ(),
                effectiveRadius,
                entries
            )
        );
    }

    public byte @Nullable [] respondServuxNbt(
        final UUID playerId,
        final TechnicalProtocolCodecs.ServuxNbtPacket packet
    ) {
        final ServerPlayer player = resolvePlayer(playerId);
        if (player == null) {
            return null;
        }
        if (packet.packetType() == TechnicalProtocolCodecs.SERVUX_PACKET_C2S_METADATA_REQUEST) {
            final CompoundTag meta = new CompoundTag();
            meta.putString("id", TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES);
            meta.putInt("version", 2);
            meta.putString("servux", "GoldLeaf");
            meta.putInt("timeout", 30_000);
            return TechnicalProtocolCodecs.encodeServuxNbtPacket(
                new TechnicalProtocolCodecs.ServuxNbtPacket(TechnicalProtocolCodecs.SERVUX_PACKET_S2C_METADATA, meta)
            );
        }
        if (packet.packetType() == TechnicalProtocolCodecs.SERVUX_PACKET_C2S_STRUCTURE_DATA_REQUEST) {
            final ServerLevel level = player.level();
            final int centerX = packet.payload().getIntOr("cx", player.chunkPosition().x());
            final int centerZ = packet.payload().getIntOr("cz", player.chunkPosition().z());
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            final int configMax = (cfg != null && cfg.protocols != null)
                ? Math.max(1, cfg.protocols.servuxMaxStructureRadius)
                : 128;
            final int requestedRadius = Math.max(1, packet.payload().getIntOr("radius", 8));
            final int effectiveRadius = Math.min(Math.min(requestedRadius, configMax), MAX_REGION_SCAN_RADIUS_CHUNKS);
            final List<TechnicalProtocolCodecs.ServuxStructureEntry> entries = collectLoadedRegionStructures(
                level,
                centerX,
                centerZ,
                effectiveRadius
            );
            final CompoundTag root = new CompoundTag();
            final ListTag structuresTag = new ListTag();
            for (final TechnicalProtocolCodecs.ServuxStructureEntry entry : entries) {
                final CompoundTag sTag = new CompoundTag();
                sTag.putString("id", entry.structureId());
                sTag.putInt("ChunkX", entry.chunkX());
                sTag.putInt("ChunkZ", entry.chunkZ());
                sTag.put("BB", new IntArrayTag(new int[] {
                    entry.minX(), entry.minY(), entry.minZ(),
                    entry.maxX(), entry.maxY(), entry.maxZ()
                }));
                final ListTag children = new ListTag();
                for (final int[] piece : entry.pieceBoxes()) {
                    final CompoundTag pTag = new CompoundTag();
                    pTag.put("BB", new IntArrayTag(piece));
                    children.add(pTag);
                }
                sTag.put("Children", children);
                structuresTag.add(sTag);
            }
            root.put("Structures", structuresTag);
            return TechnicalProtocolCodecs.encodeServuxNbtPacket(
                new TechnicalProtocolCodecs.ServuxNbtPacket(TechnicalProtocolCodecs.SERVUX_PACKET_S2C_STRUCTURE_DATA, root)
            );
        }
        return null;
    }

    private static List<TechnicalProtocolCodecs.ServuxStructureEntry> collectLoadedRegionStructures(
        final ServerLevel level,
        final int centerChunkX,
        final int centerChunkZ,
        final int radiusChunks
    ) {
        final List<TechnicalProtocolCodecs.ServuxStructureEntry> results = new ArrayList<>();
        final Registry<Structure> structureRegistry = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
        for (int dx = -radiusChunks; dx <= radiusChunks && results.size() < MAX_STRUCTURES_PER_RESPONSE; dx++) {
            for (int dz = -radiusChunks; dz <= radiusChunks && results.size() < MAX_STRUCTURES_PER_RESPONSE; dz++) {
                final int cx = centerChunkX + dx;
                final int cz = centerChunkZ + dz;
                // Strictly respect Folia region ownership and never trigger sync chunk loads (F-001..F-003, S-005).
                if (!TickThread.isTickThreadFor(level, cx, cz)) {
                    continue;
                }
                final LevelChunk chunk = level.getChunkIfLoaded(cx, cz);
                if (chunk == null) {
                    continue;
                }
                final Map<Structure, StructureStart> starts = chunk.getAllStarts();
                if (starts.isEmpty()) {
                    continue;
                }
                for (final Map.Entry<Structure, StructureStart> entry : starts.entrySet()) {
                    if (results.size() >= MAX_STRUCTURES_PER_RESPONSE) {
                        break;
                    }
                    final StructureStart start = entry.getValue();
                    if (start == null || !start.isValid()) {
                        continue;
                    }
                    final Identifier key = structureRegistry.getKey(entry.getKey());
                    final String id = key != null ? key.toString() : "minecraft:unknown";
                    final BoundingBox bb = start.getBoundingBox();
                    final List<StructurePiece> pieces = start.getPieces();
                    final int pieceLimit = Math.min(pieces.size(), MAX_PIECES_PER_STRUCTURE);
                    final List<int[]> pieceBoxes = new ArrayList<>(pieceLimit);
                    for (int i = 0; i < pieceLimit; i++) {
                        final BoundingBox pbb = pieces.get(i).getBoundingBox();
                        pieceBoxes.add(new int[] {
                            pbb.minX(), pbb.minY(), pbb.minZ(),
                            pbb.maxX(), pbb.maxY(), pbb.maxZ()
                        });
                    }
                    results.add(new TechnicalProtocolCodecs.ServuxStructureEntry(
                        id,
                        cx,
                        cz,
                        bb.minX(), bb.minY(), bb.minZ(),
                        bb.maxX(), bb.maxY(), bb.maxZ(),
                        List.copyOf(pieceBoxes)
                    ));
                }
            }
        }
        return results;
    }

    // ---- Jade (reach-bounded, region-owned block-entity & entity inspection) ----

    public byte @Nullable [] respondJade(
        final UUID playerId,
        final TechnicalProtocolCodecs.JadeInspectRequest req
    ) {
        final ServerPlayer player = resolvePlayer(playerId);
        if (player == null) {
            return null;
        }
        final ServerLevel level = player.level();
        if (req.entityId() >= 0) {
            return inspectEntity(player, level, req);
        }
        return inspectBlock(player, level, req);
    }

    private static byte @Nullable [] inspectEntity(
        final ServerPlayer player,
        final ServerLevel level,
        final TechnicalProtocolCodecs.JadeInspectRequest req
    ) {
        final Entity target = level.getEntity(req.entityId());
        if (target == null || !TickThread.isTickThreadFor(target)) {
            return null;
        }
        if (target.isInvisibleTo(player) || target.distanceToSqr(player) > MAX_JADE_INSPECT_DISTANCE_SQ) {
            return null;
        }
        final Identifier key = BuiltInRegistries.ENTITY_TYPE.getKey(target.getType());
        final String targetId = key.toString();
        final Map<String, Integer> metrics = new LinkedHashMap<>();
        if (target instanceof LivingEntity living) {
            metrics.put("health_x10", Math.round(living.getHealth() * 10.0f));
            metrics.put("max_health_x10", Math.round(living.getMaxHealth() * 10.0f));
            metrics.put("armor", living.getArmorValue());
        }
        if (target instanceof AbstractVillager villager) {
            metrics.put("offers", villager.getOffers().size());
        }
        if (target instanceof AgeableMob ageable) {
            metrics.put("age", ageable.getAge());
        }
        return TechnicalProtocolCodecs.encodeJadeInspectResponse(
            new TechnicalProtocolCodecs.JadeInspectResponse(
                target.getBlockX(),
                target.getBlockY(),
                target.getBlockZ(),
                target.getId(),
                targetId,
                false,
                metrics
            )
        );
    }

    private static byte @Nullable [] inspectBlock(
        final ServerPlayer player,
        final ServerLevel level,
        final TechnicalProtocolCodecs.JadeInspectRequest req
    ) {
        final BlockPos pos = new BlockPos(req.blockX(), req.blockY(), req.blockZ());
        if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > MAX_JADE_INSPECT_DISTANCE_SQ) {
            return null;
        }
        final int cx = pos.getX() >> 4;
        final int cz = pos.getZ() >> 4;
        if (!TickThread.isTickThreadFor(level, cx, cz)) {
            return null;
        }
        final LevelChunk chunk = level.getChunkIfLoaded(cx, cz);
        if (chunk == null) {
            return null;
        }
        final BlockState state = chunk.getBlockState(pos);
        final Identifier blockKey = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        final String targetId = blockKey.toString();
        final Map<String, Integer> metrics = new LinkedHashMap<>();
        boolean locked = false;

        final BlockEntity blockEntity = chunk.getBlockEntity(pos);
        if (blockEntity instanceof BaseContainerBlockEntity baseContainer) {
            if (baseContainer.isLocked() && !baseContainer.canOpen(player)) {
                locked = true;
            } else {
                appendContainerMetrics(baseContainer, metrics);
            }
        } else if (blockEntity instanceof Container container) {
            appendContainerMetrics(container, metrics);
        }

        if (!locked && blockEntity instanceof AbstractFurnaceBlockEntity furnace) {
            metrics.put("lit_time", furnace.litTimeRemaining);
            metrics.put("cook_progress", furnace.cookingTimer);
            metrics.put("cook_total", furnace.cookingTotalTime);
        }
        if (blockEntity instanceof BeehiveBlockEntity beehive) {
            metrics.put("bee_count", beehive.getOccupantCount());
            metrics.put("honey_level", BeehiveBlockEntity.getHoneyLevel(state));
            metrics.put("sedated", beehive.isSedated() ? 1 : 0);
        }
        if (blockEntity instanceof LecternBlockEntity lectern) {
            metrics.put("has_book", lectern.hasBook() ? 1 : 0);
            metrics.put("page", lectern.getPage());
        }

        return TechnicalProtocolCodecs.encodeJadeInspectResponse(
            new TechnicalProtocolCodecs.JadeInspectResponse(
                req.blockX(),
                req.blockY(),
                req.blockZ(),
                -1,
                targetId,
                locked,
                metrics
            )
        );
    }

    private static void appendContainerMetrics(final Container container, final Map<String, Integer> metrics) {
        final int size = container.getContainerSize();
        int occupiedSlots = 0;
        int totalItems = 0;
        for (int i = 0; i < size; i++) {
            final ItemStack stack = container.getItem(i);
            if (!stack.isEmpty()) {
                occupiedSlots++;
                totalItems += stack.getCount();
            }
        }
        metrics.put("slots", size);
        metrics.put("occupied_slots", occupiedSlots);
        metrics.put("total_items", totalItems);
    }

    // ---- Syncmatica (bounded, path-safe placement registry with async disk persistence) ----

    public byte @Nullable [] respondSyncmatica(
        final UUID playerId,
        final TechnicalProtocolCodecs.SyncmaticaPlacementHeader header
    ) {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int maxBytes = (cfg != null && cfg.protocols != null)
            ? Math.max(1024, cfg.protocols.syncmaticaMaxFileBytes)
            : 2 * 1024 * 1024;
        if (!TechnicalProtocolCodecs.isSafeSyncmaticaName(header.name())) {
            LOGGER.warn("[GoldLeaf-Protocol S-004] Rejected unsafe Syncmatica placement name '{}' from {}",
                header.name(), playerId);
            return TechnicalProtocolCodecs.encodeSyncmaticaAck(
                new TechnicalProtocolCodecs.SyncmaticaPlacementAck(
                    header.placementId(), false, this.syncmaticaPlacements.size(), "INVALID_NAME"
                )
            );
        }
        if (header.fileBytes() < 1 || header.fileBytes() > maxBytes) {
            return TechnicalProtocolCodecs.encodeSyncmaticaAck(
                new TechnicalProtocolCodecs.SyncmaticaPlacementAck(
                    header.placementId(), false, this.syncmaticaPlacements.size(), "FILE_TOO_LARGE"
                )
            );
        }
        if (!this.syncmaticaPlacements.containsKey(header.placementId())
            && this.syncmaticaPlacements.size() >= MAX_SYNCMATICA_PLACEMENTS) {
            return TechnicalProtocolCodecs.encodeSyncmaticaAck(
                new TechnicalProtocolCodecs.SyncmaticaPlacementAck(
                    header.placementId(), false, this.syncmaticaPlacements.size(), "QUOTA_EXCEEDED"
                )
            );
        }
        final SyncmaticaPlacementRecord record = new SyncmaticaPlacementRecord(
            header.placementId(),
            playerId,
            header.name(),
            header.fileBytes(),
            System.currentTimeMillis()
        );
        this.syncmaticaPlacements.put(header.placementId(), record);
        scheduleAsyncPlacementPersist();
        return TechnicalProtocolCodecs.encodeSyncmaticaAck(
            new TechnicalProtocolCodecs.SyncmaticaPlacementAck(
                header.placementId(), true, this.syncmaticaPlacements.size(), "ACCEPTED"
            )
        );
    }

    public int syncmaticaPlacementCount() {
        return this.syncmaticaPlacements.size();
    }

    public @Nullable SyncmaticaPlacementRecord getSyncmaticaPlacement(final UUID placementId) {
        return placementId == null ? null : this.syncmaticaPlacements.get(placementId);
    }

    CompletableFuture<Void> flushSyncmaticaAsyncForTest() {
        return CompletableFuture.runAsync(() -> {}, this.syncmaticaIoExecutor);
    }

    public void shutdown() {
        this.syncmaticaIoExecutor.shutdown();
    }

    private void scheduleAsyncPlacementPersist() {
        final Path storageDir = resolveSyncmaticaStorageDir();
        if (storageDir == null) {
            return;
        }
        final List<SyncmaticaPlacementRecord> snapshot = new ArrayList<>(this.syncmaticaPlacements.values());
        this.syncmaticaIoExecutor.execute(() -> writePlacementIndex(storageDir, snapshot));
    }

    private @Nullable Path resolveSyncmaticaStorageDir() {
        if (this.explicitStorageDir != null) {
            return this.explicitStorageDir;
        }
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) { // NOSONAR java:S2583 MinecraftServer.getServer() is null prior to server startup
            return null;
        }
        return server.getServerDirectory().resolve("goldleaf-syncmatica");
    }

    private static void writePlacementIndex(
        final Path storageDir,
        final List<SyncmaticaPlacementRecord> snapshot
    ) {
        try {
            Files.createDirectories(storageDir);
            final StringBuilder json = new StringBuilder(64 + snapshot.size() * 128);
            json.append("[\n");
            for (int i = 0; i < snapshot.size(); i++) {
                final SyncmaticaPlacementRecord rec = snapshot.get(i);
                json.append("  {\"placementId\":\"").append(rec.placementId())
                    .append("\",\"ownerId\":\"").append(rec.ownerId())
                    .append("\",\"name\":\"").append(escapeJson(rec.name()))
                    .append("\",\"fileBytes\":").append(rec.fileBytes())
                    .append(",\"updatedAt\":").append(rec.updatedAtEpochMillis())
                    .append('}');
                if (i + 1 < snapshot.size()) {
                    json.append(',');
                }
                json.append('\n');
            }
            json.append("]\n");
            final Path tmp = storageDir.resolve("placements.json.tmp");
            final Path target = storageDir.resolve("placements.json");
            Files.writeString(
                tmp,
                json.toString(),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            );
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Protocol S-004] Failed persisting Syncmatica placement index under {}", storageDir, ex);
        }
    }

    private static String escapeJson(final String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static @Nullable ServerPlayer resolvePlayer(final UUID playerId) {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null || server.getPlayerList() == null) {
            return null;
        }
        return server.getPlayerList().getPlayer(playerId);
    }
}
