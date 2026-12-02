package dev.leafcraft.goldleaf.sharding;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.logging.LogUtils;
import io.papermc.paper.sharding.ShardStateContributor;
import io.papermc.paper.sharding.ShardStateService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntitySpawnRequest;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Built-in GoldLeaf {@link ShardStateContributor} registrations for vanilla advancements,
 * statistics, and nearby unmounted companion entities (tamed pets and leashed mobs)
 * ({@code goldleaf-ADR-034}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>All capture and apply work runs strictly in-memory on the player's owning Folia region thread
 * with zero tick-thread disk I/O ({@code S-005}).</p>
 */
public final class BuiltInShardingDataContributors {

    private static final Logger LOGGER = LogUtils.getLogger();

    public static final String OWNER_ID = "goldleaf:builtin";
    public static final String ADVANCEMENTS_STATS_ID = "goldleaf:advancements-stats";
    public static final String VANILLA_COMPANIONS_ID = "goldleaf:vanilla-companions";
    public static final String HUD_SUBSCRIPTION_ID = "goldleaf:hud";

    private static final byte PAYLOAD_CODEC_RAW = 0;
    private static final byte PAYLOAD_CODEC_GZIP = 1;
    private static final int GZIP_THRESHOLD_BYTES = 256;
    private static final double COMPANION_SCAN_RADIUS = 24.0D;
    private static final long PENDING_DISCARD_TTL_MS = 15_000L;
    private static final int MAX_PENDING_DISCARD_PLAYERS = 256;

    private record PendingCompanionDiscard(List<Entity> entities, long expiresAtMs) {
    }

    private static final ConcurrentHashMap<UUID, PendingCompanionDiscard> PENDING_COMPANION_DISCARDS =
        new ConcurrentHashMap<>();

    private BuiltInShardingDataContributors() {
    }

    /**
     * Registers both built-in contributors on {@code service}. Idempotent via owner cleanup.
     */
    public static List<ShardStateService.RegistrationHandle> registerAll(final ShardStateService service) {
        Objects.requireNonNull(service, "service");
        final List<ShardStateService.RegistrationHandle> handles = new ArrayList<>(3);
        handles.add(service.registerContributor(new AdvancementsStatsContributor()));
        handles.add(service.registerContributor(new VanillaCompanionsContributor()));
        handles.add(service.registerContributor(new HudSubscriptionContributor()));
        return handles;
    }

    /**
     * Discards companion entities previously captured for {@code playerId} once the origin shard's
     * {@code PlayerList#remove} confirms the player actually disconnected during an active handoff
     * ({@code S-002}, {@code S-005}). If a handoff is aborted and the player never disconnects,
     * entries expire after {@value #PENDING_DISCARD_TTL_MS} ms without removing the entities.
     */
    public static int discardPendingCompanionsOnHandoffDisconnect(final @Nullable UUID playerId) {
        if (playerId == null) {
            return 0;
        }
        final PendingCompanionDiscard pending = PENDING_COMPANION_DISCARDS.remove(playerId);
        if (pending == null || System.currentTimeMillis() >= pending.expiresAtMs()) {
            return 0;
        }
        int discarded = 0;
        for (final Entity entity : pending.entities()) {
            if (entity == null || entity.isRemoved()) {
                continue;
            }
            if (TickThread.isTickThreadFor(entity)) {
                discardCompanionEntity(entity);
            } else {
                entity.getBukkitEntity().taskScheduler.schedule(
                    (final Entity scheduled) -> discardCompanionEntity(scheduled),
                    null,
                    1L
                );
            }
            discarded++;
        }
        return discarded;
    }

    static void recordPendingCompanionDiscard(final UUID playerId, final List<Entity> entities, final long nowMs) {
        if (PENDING_COMPANION_DISCARDS.size() >= MAX_PENDING_DISCARD_PLAYERS) {
            PENDING_COMPANION_DISCARDS.entrySet().removeIf(e -> nowMs >= e.getValue().expiresAtMs());
        }
        PENDING_COMPANION_DISCARDS.put(
            playerId,
            new PendingCompanionDiscard(List.copyOf(entities), nowMs + PENDING_DISCARD_TTL_MS)
        );
    }

    static int pendingCompanionDiscardCount() {
        return PENDING_COMPANION_DISCARDS.size();
    }

    static void clearPendingCompanionDiscards() {
        PENDING_COMPANION_DISCARDS.clear();
    }

    private static void discardCompanionEntity(final Entity entity) {
        if (entity.isRemoved()) {
            return;
        }
        if (entity instanceof Leashable leashable && leashable.isLeashed()) {
            leashable.setLeashData(null);
        }
        entity.setRemoved(Entity.RemovalReason.DISCARDED, org.bukkit.event.entity.EntityRemoveEvent.Cause.PLUGIN);
    }

    /**
     * Encodes advancement and statistics JSON strings into a compact binary payload (GZIP-compressed
     * when above {@value #GZIP_THRESHOLD_BYTES} bytes).
     */
    public static byte[] encodeAdvancementsStatsPayload(
        final @Nullable String advancementsJson,
        final @Nullable String statsJson
    ) throws IOException {
        final byte[] advBytes = advancementsJson != null ? advancementsJson.getBytes(StandardCharsets.UTF_8) : new byte[0];
        final byte[] statsBytes = statsJson != null ? statsJson.getBytes(StandardCharsets.UTF_8) : new byte[0];
        final ByteArrayOutputStream rawOut = new ByteArrayOutputStream(8 + advBytes.length + statsBytes.length);
        try (DataOutputStream dos = new DataOutputStream(rawOut)) {
            dos.writeInt(advBytes.length);
            dos.write(advBytes);
            dos.writeInt(statsBytes.length);
            dos.write(statsBytes);
        }
        final byte[] raw = rawOut.toByteArray();
        if (raw.length > GZIP_THRESHOLD_BYTES) {
            final ByteArrayOutputStream gzOut = new ByteArrayOutputStream(raw.length / 2 + 16);
            gzOut.write(PAYLOAD_CODEC_GZIP);
            try (GZIPOutputStream gzip = new GZIPOutputStream(gzOut)) {
                gzip.write(raw);
            }
            final byte[] compressed = gzOut.toByteArray();
            if (compressed.length < raw.length + 1) {
                return compressed;
            }
        }
        final byte[] prefixed = new byte[raw.length + 1];
        prefixed[0] = PAYLOAD_CODEC_RAW;
        System.arraycopy(raw, 0, prefixed, 1, raw.length);
        return prefixed;
    }

    /**
     * Decodes a payload produced by {@link #encodeAdvancementsStatsPayload}.
     */
    public static DecodedAdvancementsStats decodeAdvancementsStatsPayload(final byte[] payload) throws IOException {
        if (payload == null || payload.length < 9) {
            throw new IOException("Truncated advancements/stats payload");
        }
        final byte codec = payload[0];
        final byte[] raw;
        if (codec == PAYLOAD_CODEC_RAW) {
            raw = new byte[payload.length - 1];
            System.arraycopy(payload, 1, raw, 0, raw.length);
        } else if (codec == PAYLOAD_CODEC_GZIP) {
            try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(payload, 1, payload.length - 1))) {
                final ByteArrayOutputStream out = new ByteArrayOutputStream();
                final byte[] buf = new byte[4096];
                int total = 0;
                int n;
                while ((n = gzip.read(buf)) >= 0) {
                    total += n;
                    if (total > ShardStateContributor.MAX_CONTRIBUTION_PAYLOAD_BYTES * 8) {
                        throw new IOException("Decompressed advancements/stats payload exceeds safety cap");
                    }
                    out.write(buf, 0, n);
                }
                raw = out.toByteArray();
            }
        } else {
            throw new IOException("Unsupported advancements/stats payload codec: " + codec);
        }
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(raw))) {
            final int advLen = dis.readInt();
            if (advLen < 0 || advLen > raw.length) {
                throw new IOException("Invalid advancements JSON length: " + advLen);
            }
            final byte[] advBytes = new byte[advLen];
            dis.readFully(advBytes);
            final int statsLen = dis.readInt();
            if (statsLen < 0 || statsLen > raw.length) {
                throw new IOException("Invalid stats JSON length: " + statsLen);
            }
            final byte[] statsBytes = new byte[statsLen];
            dis.readFully(statsBytes);
            return new DecodedAdvancementsStats(
                advLen > 0 ? new String(advBytes, StandardCharsets.UTF_8) : "",
                statsLen > 0 ? new String(statsBytes, StandardCharsets.UTF_8) : ""
            );
        }
    }

    public record DecodedAdvancementsStats(String advancementsJson, String statsJson) {
    }

    private static final class AdvancementsStatsContributor implements ShardStateContributor {

        @Override
        public String contributorId() {
            return ADVANCEMENTS_STATS_ID;
        }

        @Override
        public String ownerId() {
            return OWNER_ID;
        }

        @Override
        // Defensive null guards for headless/test ServerPlayer stubs.
        @SuppressWarnings("java:S2583")
        public @Nullable StateContribution capturePlayerState(final PlayerStateContext context) {
            final ServerPlayer player = GoldLeafShardStateService.currentHandoffPlayer();
            if (player == null) {
                return null;
            }
            try {
                final PlayerAdvancements advancements = player.getAdvancements();
                final ServerStatsCounter stats = player.getStats();
                final String advJson = advancements != null ? advancements.exportProgressJson() : "";
                final String statsJson = stats != null ? stats.exportStatsJson() : "";
                if (advJson.isEmpty() && statsJson.isEmpty()) {
                    return null;
                }
                final byte[] payload = encodeAdvancementsStatsPayload(advJson, statsJson);
                if (payload.length > MAX_CONTRIBUTION_PAYLOAD_BYTES) {
                    LOGGER.warn(
                        "[GoldLeaf-Shard S-004] Advancements/stats payload for {} ({} B) exceeds {} B cap; skipping inline sync",
                        player.getPlainTextName(),
                        payload.length,
                        MAX_CONTRIBUTION_PAYLOAD_BYTES
                    );
                    return null;
                }
                return StateContribution.ofPayload(PayloadFormat.FIELD_DELTA, 1L, payload);
            } catch (final IOException | RuntimeException ex) {
                LOGGER.warn(
                    "[GoldLeaf-Shard S-004] Failed to capture advancements/stats for {}",
                    player.getPlainTextName(),
                    ex
                );
                return null;
            }
        }

        @Override
        public void applyPlayerState(final PlayerStateContext context, final StateContribution contribution) {
            final ServerPlayer player = GoldLeafShardStateService.currentHandoffPlayer();
            if (player == null) {
                return;
            }
            final byte[] payload = contribution.payload();
            if (payload.length == 0) {
                return;
            }
            try {
                final DecodedAdvancementsStats decoded = decodeAdvancementsStatsPayload(payload);
                final MinecraftServer server = player.level().getServer();
                if (server == null) {
                    return;
                }
                final PlayerAdvancements advancements = player.getAdvancements();
                if (advancements != null && !decoded.advancementsJson().isBlank()) {
                    advancements.importProgressJson(server.getAdvancements(), decoded.advancementsJson());
                }
                final ServerStatsCounter stats = player.getStats();
                if (stats != null && !decoded.statsJson().isBlank()) {
                    if (stats.importStatsJson(server.getFixerUpper(), decoded.statsJson())) {
                        stats.sendStats(player);
                    }
                }
            } catch (final IOException | RuntimeException ex) {
                LOGGER.warn(
                    "[GoldLeaf-Shard S-004] Failed to apply advancements/stats for {}",
                    player.getPlainTextName(),
                    ex
                );
            }
        }
    }

    private static final class VanillaCompanionsContributor implements ShardStateContributor {

        @Override
        public String contributorId() {
            return VANILLA_COMPANIONS_ID;
        }

        @Override
        public String ownerId() {
            return OWNER_ID;
        }

        @Override
        public @Nullable StateContribution capturePlayerState(final PlayerStateContext context) {
            final ServerPlayer player = GoldLeafShardStateService.currentHandoffPlayer();
            if (player == null) {
                return null;
            }
            final ServerLevel level = player.level();
            final List<Entity> candidates = collectCompanionCandidates(player, level);
            if (candidates.isEmpty()) {
                return null;
            }
            final List<CompanionEntityRecord> records = new ArrayList<>();
            final List<Entity> capturedEntities = new ArrayList<>();
            for (final Entity entity : candidates) {
                if (records.size() >= MAX_COMPANIONS_PER_CONTRIBUTION) {
                    break;
                }
                final CompanionEntityRecord record = serializeCompanionEntity(player, level, entity);
                if (record != null) {
                    records.add(record);
                    capturedEntities.add(entity);
                }
            }
            if (records.isEmpty()) {
                return null;
            }
            // Defer origin discard until PlayerList#remove confirms the handoff disconnect so an
            // aborted/rejected proxy switch never loses pets or leashed mobs.
            recordPendingCompanionDiscard(player.getUUID(), capturedEntities, System.currentTimeMillis());
            return StateContribution.ofCompanions(1L, records);
        }

        // level.getCurrentWorldData() can be null off-region-thread or in headless tests.
        @SuppressWarnings("java:S2583")
        private static List<Entity> collectCompanionCandidates(final ServerPlayer player, final ServerLevel level) {
            final io.papermc.paper.threadedregions.RegionizedWorldData worldData = level.getCurrentWorldData();
            if (worldData == null) {
                return List.of();
            }
            final double maxDistSq = COMPANION_SCAN_RADIUS * COMPANION_SCAN_RADIUS;
            final List<Entity> candidates = new ArrayList<>();
            for (final Entity entity : worldData.getLocalEntitiesCopy()) {
                if (isEligibleCompanion(player, entity, maxDistSq)) {
                    candidates.add(entity);
                }
            }
            return candidates;
        }

        private static boolean isEligibleCompanion(
            final ServerPlayer player,
            final @Nullable Entity entity,
            final double maxDistSq
        ) {
            if (entity == null || entity == player || !entity.isAlive() || entity.isRemoved() || entity instanceof ServerPlayer) {
                return false;
            }
            if (!TickThread.isTickThreadFor(entity) || entity.distanceToSqr(player) > maxDistSq) {
                return false;
            }
            // Ridden vehicles are already serialized by vanilla ServerPlayer#saveWithoutId ("RootVehicle").
            if (entity == player.getVehicle() || entity == player.getRootVehicle()) {
                return false;
            }
            if (isLeashedToPlayer(entity, player)) {
                return true;
            }
            if (entity instanceof TamableAnimal pet && pet.isTame() && !pet.isInSittingPose()) {
                final net.minecraft.world.entity.EntityReference<net.minecraft.world.entity.LivingEntity> ownerRef =
                    pet.getOwnerReference();
                return ownerRef != null && player.getUUID().equals(ownerRef.getUUID());
            }
            return false;
        }

        private static boolean isLeashedToPlayer(final Entity entity, final ServerPlayer player) {
            if (!(entity instanceof Leashable leashable) || !leashable.isLeashed()) {
                return false;
            }
            final Leashable.LeashData data = leashable.getLeashData();
            return data != null && data.leashHolder == player;
        }

        private static @Nullable CompanionEntityRecord serializeCompanionEntity(
            final ServerPlayer player,
            final ServerLevel level,
            final Entity entity
        ) {
            final CompanionRole role = isLeashedToPlayer(entity, player) ? CompanionRole.LEASHED : CompanionRole.PET;
            try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(entity.problemPath(), LOGGER)) {
                final TagValueOutput output = TagValueOutput.createWithContext(reporter, level.registryAccess());
                if (!entity.saveAsPassenger(output)) {
                    return null;
                }
                final CompoundTag entityTag = output.buildResult();
                final ByteArrayOutputStream baos = new ByteArrayOutputStream();
                NbtIo.writeCompressed(entityTag, baos);
                final byte[] nbtBytes = baos.toByteArray();
                if (nbtBytes.length > MAX_COMPANION_NBT_BYTES) {
                    LOGGER.warn(
                        "[GoldLeaf-Shard S-004] Companion entity {} ({} B) exceeds {} B cap; skipping",
                        entity.getUUID(),
                        nbtBytes.length,
                        MAX_COMPANION_NBT_BYTES
                    );
                    return null;
                }
                final String typeKey = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
                return new CompanionEntityRecord(
                    entity.getUUID(),
                    typeKey,
                    role,
                    entity.getX() - player.getX(),
                    entity.getY() - player.getY(),
                    entity.getZ() - player.getZ(),
                    nbtBytes
                );
            } catch (final IOException | RuntimeException ex) {
                LOGGER.warn(
                    "[GoldLeaf-Shard S-004] Failed to serialize companion entity {} for {}",
                    entity.getUUID(),
                    player.getPlainTextName(),
                    ex
                );
                return null;
            }
        }

        @Override
        public void applyPlayerState(final PlayerStateContext context, final StateContribution contribution) {
            final ServerPlayer player = GoldLeafShardStateService.currentHandoffPlayer();
            if (player == null || contribution.companions().isEmpty()) {
                return;
            }
            final ServerLevel level = player.level();
            for (final CompanionEntityRecord record : contribution.companions()) {
                try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(player.problemPath(), LOGGER)) {
                    final CompoundTag entityTag = NbtIo.readCompressed(
                        new ByteArrayInputStream(record.nbtPayload()),
                        NbtAccounter.unlimitedHeap()
                    );
                    final Optional<Entity> created = EntityType.create(
                        TagValueInput.create(reporter, level.registryAccess(), entityTag),
                        level,
                        new EntitySpawnRequest(EntitySpawnReason.LOAD, false)
                    );
                    if (created.isEmpty()) {
                        LOGGER.warn(
                            "[GoldLeaf-Shard S-004] Could not instantiate companion entity type '{}' ({}) for {}",
                            record.entityTypeKey(),
                            record.entityId(),
                            player.getPlainTextName()
                        );
                        continue;
                    }
                    final Entity entity = created.get();
                    entity.setPos(
                        player.getX() + record.offsetX(),
                        player.getY() + record.offsetY(),
                        player.getZ() + record.offsetZ()
                    );
                    level.addFreshEntity(entity, org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.DEFAULT);
                    if (record.role() == CompanionRole.LEASHED && entity instanceof Leashable leashable) {
                        leashable.setLeashedTo(player, true);
                    }
                } catch (final IOException | RuntimeException ex) {
                    LOGGER.warn(
                        "[GoldLeaf-Shard S-004] Failed to restore companion entity {} for {}",
                        record.entityId(),
                        player.getPlainTextName(),
                        ex
                    );
                }
            }
        }
    }

    /**
     * Carries the player's {@code /goldleaf hud} opt-in subscription across seamless shard
     * handoffs ({@code goldleaf-ADR-034}, {@code goldleaf-ADR-011}, {@code S-005}).
     */
    private static final class HudSubscriptionContributor implements ShardStateContributor {

        private static final byte[] ENABLED_MARKER = new byte[]{1};

        @Override
        public String contributorId() {
            return HUD_SUBSCRIPTION_ID;
        }

        @Override
        public String ownerId() {
            return OWNER_ID;
        }

        @Override
        public @Nullable StateContribution capturePlayerState(final PlayerStateContext context) {
            if (!dev.leafcraft.goldleaf.diagnostics.RegionHealthSnapshot.global().isHudSubscribed(context.playerId())) {
                return null;
            }
            return StateContribution.ofPayload(PayloadFormat.FIELD_DELTA, 1L, ENABLED_MARKER);
        }

        @Override
        public void applyPlayerState(final PlayerStateContext context, final StateContribution contribution) {
            if (contribution.payload().length > 0 && contribution.payload()[0] == 1) {
                dev.leafcraft.goldleaf.diagnostics.RegionHealthSnapshot.global()
                    .setHudEnabled(context.playerId(), true);
            }
        }
    }
}
