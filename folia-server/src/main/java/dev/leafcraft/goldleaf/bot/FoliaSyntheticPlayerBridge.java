package dev.leafcraft.goldleaf.bot;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.player.ChunkSystemServerPlayer;
import com.mojang.authlib.GameProfile;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.Connection;
import net.minecraft.network.UnconfiguredPipelineHandler;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 Folia region-scheduler dispatcher and loopback NMS {@link ServerPlayer} lifecycle bridge
 * for {@link SyntheticPlayerService} ({@code goldleaf-ADR-015}).
 *
 * <p>Routes synthetic player spawns, actions, region-owned {@link SyntheticPlayerController} ticks,
 * teleports, and despawns onto the target chunk's owning Folia region thread ({@code F-001}..{@code F-003},
 * {@code S-005}). On a live server, each synthetic player attaches a real NMS {@link ServerPlayer}
 * backed by a zero-socket Netty {@link EmbeddedChannel} loopback with an outbound discard sink,
 * explicit {@code RegionizedPlayerChunkLoader} retention/removal hygiene, and clean {@code S-002}
 * teardown on despawn, owner disconnect, or shutdown.</p>
 *
 * @governedBy goldleaf-ADR-015
 * @trace REQ-RTP-S-002, REQ-RTP-S-004, REQ-RTP-S-005
 */
public final class FoliaSyntheticPlayerBridge implements SyntheticPlayerService.RegionDispatcher,
    SyntheticPlayerService.LifecycleBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger(FoliaSyntheticPlayerBridge.class);
    private static final double MAX_INTERACT_REACH_SQ = 5.5 * 5.5;
    private static final int MAX_OBSERVED_ENTITIES = 32;
    private static final Direction[] DIRECTIONS_BY_ORDINAL = {
        Direction.DOWN,
        Direction.UP,
        Direction.NORTH,
        Direction.SOUTH,
        Direction.WEST,
        Direction.EAST
    };

    static final class LoopbackOutboundSink extends ChannelOutboundHandlerAdapter {
        private final @Nullable ServerPlayer player;
        private final @Nullable LongConsumer keepAliveObserver;

        LoopbackOutboundSink() {
            this(null, null);
        }

        LoopbackOutboundSink(final @Nullable ServerPlayer player) {
            this(player, null);
        }

        LoopbackOutboundSink(
            final @Nullable ServerPlayer player,
            final @Nullable LongConsumer keepAliveObserver
        ) {
            this.player = player;
            this.keepAliveObserver = keepAliveObserver;
        }

        @Override
        public void write(
            final ChannelHandlerContext ctx,
            final Object msg,
            final ChannelPromise promise
        ) {
            if (msg instanceof ClientboundKeepAlivePacket keepAlive) {
                final long id = keepAlive.getId();
                if (this.keepAliveObserver != null) {
                    this.keepAliveObserver.accept(id);
                }
                if (this.player != null && this.player.connection != null) {
                    this.player.connection.handleKeepAlive(new ServerboundKeepAlivePacket(id));
                }
            }
            ReferenceCountUtil.release(msg);
            promise.setSuccess();
        }
    }

    static final class LoopbackBotSession {
        final ServerPlayer player;
        final Connection connection;
        final EmbeddedChannel channel;
        final AtomicBoolean detached = new AtomicBoolean(false);
        @Nullable ServerLevel miningLevel;
        @Nullable BlockPos miningPos;
        float miningProgress;
        long lastMineGameTick = Long.MIN_VALUE;
        int lastCrackStage = -1;
        int miningSwingCount;
        int lastCompletedBreakSwings;
        long lastMiningTickBudget = 1L;

        LoopbackBotSession(
            final ServerPlayer player,
            final Connection connection,
            final EmbeddedChannel channel
        ) {
            this.player = player;
            this.connection = connection;
            this.channel = channel;
        }

        void clearMiningProgress(final @Nullable ServerPlayer targetPlayer, final boolean clearOverlay) {
            if (clearOverlay && this.miningLevel != null && this.miningPos != null && targetPlayer != null
                && this.miningLevel == targetPlayer.level()
                && TickThread.isTickThreadFor(this.miningLevel, this.miningPos)
                && canRunWorldDataMutation(this.miningLevel)
                && areBlockAndNeighborsOwnedAndLoaded(this.miningLevel, this.miningPos)) {
                this.miningLevel.destroyBlockProgress(targetPlayer.getId(), this.miningPos, -1);
            }
            this.miningLevel = null;
            this.miningPos = null;
            this.miningProgress = 0.0f;
            this.lastMineGameTick = Long.MIN_VALUE;
            this.lastCrackStage = -1;
            this.miningSwingCount = 0;
        }

        void disconnect(final MinecraftServer server) {
            if (!this.detached.compareAndSet(false, true)) {
                return;
            }
            clearMiningProgress(this.player, TickThread.isTickThreadFor(this.player));
            // S-002 guard: RegionizedPlayerChunkLoader#removePlayer early-returns if !isRealPlayer.
            // Ensure any attached chunk loader is always released cleanly on disconnect.
            if (((ChunkSystemServerPlayer) this.player).moonrise$getChunkLoader() != null) {
                this.player.isRealPlayer = true;
            }
            try {
                this.connection.disconnect(Component.literal("Synthetic player despawned"));
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-Bot S-002] Error disconnecting loopback connection for {}",
                    this.player.getScoreboardName(), t);
            }
            try {
                this.channel.finishAndReleaseAll();
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-Bot S-002] Error releasing EmbeddedChannel for {}",
                    this.player.getScoreboardName(), t);
            }
            // During shutdown region ticks may have stopped; only finalize PlayerList#remove when
            // thread-local region world data is bound (RegionShutdownThread tears down remaining
            // players inside per-region shutdown blocks).
            if ((!server.isRunning() || server.isStopped()) && canRunWorldDataMutation(this.player.level())) {
                try {
                    this.connection.handleDisconnection();
                } catch (final Throwable t) {
                    LOGGER.warn("[GoldLeaf-Bot S-002] Error finalizing shutdown disconnect for {}",
                        this.player.getScoreboardName(), t);
                }
            }
        }
    }

    static boolean canRunWorldDataMutation(final @Nullable ServerLevel level) {
        if (level == null) {
            return false;
        }
        final io.papermc.paper.threadedregions.RegionizedWorldData current =
            io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegionizedWorldData();
        return current != null && current.world == level;
    }

    private final ConcurrentHashMap<UUID, SyntheticPlayerHandle.PositionSnapshot> attachedPositions =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, LoopbackBotSession> liveSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ConcurrentHashMap<SyntheticPlayerAction.Kind, AtomicBoolean>>
        repeatingCancellations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, AtomicBoolean> controllerCancellations = new ConcurrentHashMap<>();

    public static void install(final SyntheticPlayerService service) {
        Objects.requireNonNull(service, "service");
        final FoliaSyntheticPlayerBridge bridge = new FoliaSyntheticPlayerBridge();
        service.setRegionDispatcher(bridge);
        service.setLifecycleBridge(bridge);
    }

    /**
     * Returns whether a synthetic player should retain Folia's native
     * {@code RegionizedPlayerChunkLoader} so it exerts realistic chunk-load and simulation-distance
     * pressure (and releases it cleanly on despawn, {@code S-002}).
     */
    public static boolean shouldRetainNativeChunkLoader(final SyntheticPlayerHandle handle) {
        Objects.requireNonNull(handle, "handle");
        return handle.isChunkLoadingAllowed();
    }

    @Override
    public void executeOnRegion(
        final String worldName,
        final int chunkX,
        final int chunkZ,
        final Runnable task
    ) {
        Objects.requireNonNull(task, "task");
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null || Bukkit.getServer() == null) {
            // Headless unit-test mode (no live Folia server booted).
            task.run();
            return;
        }
        final World world = Bukkit.getWorld(worldName);
        if (world == null) {
            LOGGER.warn("Rejecting synthetic player task for unknown world {} ({}, {}) (fail-closed, ADR-015)",
                worldName, chunkX, chunkZ);
            throw new IllegalStateException("Unknown world for synthetic player task: " + worldName);
        }
        final ServerLevel level = ((org.bukkit.craftbukkit.CraftWorld) world).getHandle();
        if (TickThread.isTickThreadFor(level, chunkX, chunkZ)) {
            task.run();
            return;
        }
        try {
            io.papermc.paper.threadedregions.RegionizedServer.getInstance().taskQueue.queueChunkTask(
                level,
                chunkX,
                chunkZ,
                task
            );
        } catch (final Throwable t) {
            LOGGER.warn("Failed scheduling synthetic player task onto owning region for {} ({}, {}); failing closed",
                worldName, chunkX, chunkZ, t);
            throw new IllegalStateException(
                "Failed scheduling synthetic player task for " + worldName + " (" + chunkX + ", " + chunkZ + ")",
                t
            );
        }
    }

    @Override
    public void onAttach(final SyntheticPlayerHandle handle) {
        Objects.requireNonNull(handle, "handle");
        final SyntheticPlayerHandle.PositionSnapshot pos = handle.positionSnapshot();
        this.attachedPositions.put(handle.uuid(), pos);
        attachLoopbackServerPlayer(handle, pos);
        if (handle.isChunkLoadingAllowed() && !this.liveSessions.containsKey(handle.uuid())) {
            updateChunkForceLoad(pos, true);
        }
    }

    @Override
    public void onAction(final SyntheticPlayerHandle handle, final SyntheticPlayerAction action) {
        Objects.requireNonNull(handle, "handle");
        Objects.requireNonNull(action, "action");
        final LoopbackBotSession session = this.liveSessions.get(handle.uuid());
        if (session == null) {
            return;
        }
        executeActionOnPlayer(handle, session, session.player, action, 1);
    }

    private boolean executeActionOnPlayer(
        final SyntheticPlayerHandle handle,
        final @Nullable LoopbackBotSession session,
        final ServerPlayer player,
        final SyntheticPlayerAction action,
        final int tickBudget
    ) {
        if (!TickThread.isTickThreadFor(player)) {
            LOGGER.warn("[GoldLeaf-Bot F-001] Skipped action {} for '{}' off owning region thread",
                action.kind(), handle.name());
            return false;
        }
        final SyntheticPlayerHandle.PositionSnapshot pos = handle.positionSnapshot();
        switch (action.kind()) {
            case LOOK -> {
                player.setYRot(action.yaw());
                player.setXRot(action.pitch());
                player.setYHeadRot(action.yaw());
                return true;
            }
            case MOVE -> {
                final int targetCx = chunkCoord(pos.x());
                final int targetCz = chunkCoord(pos.z());
                if (TickThread.isTickThreadFor(player.level(), targetCx, targetCz)) {
                    player.absSnapTo(pos.x(), pos.y(), pos.z(), pos.yaw(), pos.pitch());
                } else {
                    final World targetWorld = player.level().getWorld();
                    if (targetWorld != null) {
                        player.getBukkitEntity().teleportAsync(
                            new Location(targetWorld, pos.x(), pos.y(), pos.z(), pos.yaw(), pos.pitch())
                        );
                    }
                }
                return true;
            }
            case STEER -> {
                return applyPhysicsSteer(handle, player, action);
            }
            case SNEAK -> {
                player.setShiftKeyDown(action.continuous());
                return true;
            }
            case SPRINT -> {
                player.setSprinting(action.continuous());
                return true;
            }
            case ATTACK -> {
                player.getBukkitEntity().swingMainHand();
                final Vec3 look = player.getLookAngle();
                final AABB box = player.getBoundingBox().expandTowards(look.scale(3.5)).inflate(1.25);
                final List<LivingEntity> candidates = player.level().getEntitiesOfClass(
                    LivingEntity.class,
                    box,
                    entity -> entity != player && entity.isAlive() && TickThread.isTickThreadFor(entity)
                );
                if (!candidates.isEmpty()) {
                    player.attack(candidates.get(0));
                    return true;
                }
                return false;
            }
            case USE_ITEM -> {
                player.getBukkitEntity().swingMainHand();
                player.gameMode.useItem(player, player.level(), player.getMainHandItem(), InteractionHand.MAIN_HAND);
                return true;
            }
            case DROP_STACK -> {
                player.drop(true);
                return true;
            }
            case BREAK_BLOCK -> {
                return applyBreakBlock(session, player, action, tickBudget);
            }
            case USE_ON_BLOCK -> {
                return applyUseOnBlock(player, action);
            }
            case INTERACT_ENTITY -> {
                return applyInteractEntity(player, action);
            }
            case SELECT_SLOT -> {
                return applySelectSlot(player, action);
            }
            case CRAFT -> {
                return applySurvivalCraft(player, action.textArg());
            }
            case EAT -> {
                return applyEat(player);
            }
            case CHAT -> {
                final SyntheticPlayerService.ChatListener listener = SyntheticPlayerService.global().chatListener();
                if (listener != null) {
                    listener.onBotChat(handle, action.textArg());
                }
                return true;
            }
        }
        return false;
    }

    private boolean applyPhysicsSteer(
        final SyntheticPlayerHandle handle,
        final ServerPlayer player,
        final SyntheticPlayerAction action
    ) {
        final ServerLevel level = player.level();
        player.setSprinting(action.sprint() && action.forward() > 0.1f && !action.sneak());
        player.setShiftKeyDown(action.sneak());

        final double baseSpeed = action.sneak() ? 0.13 : (action.sprint() ? 0.28 : 0.215);
        final double yawRad = Math.toRadians(player.getYRot());
        final double sin = Math.sin(yawRad);
        final double cos = Math.cos(yawRad);

        // Minecraft yaw: forward = (-sin(yaw), +cos(yaw)), left-strafe = (+cos(yaw), +sin(yaw))
        double moveX = (-sin * action.forward() + cos * action.strafe()) * baseSpeed;
        double moveZ = (cos * action.forward() + sin * action.strafe()) * baseSpeed;
        final double horizMag = Math.hypot(moveX, moveZ);
        if (horizMag > baseSpeed && horizMag > 1.0e-6) {
            final double scale = baseSpeed / horizMag;
            moveX *= scale;
            moveZ *= scale;
        }

        final Vec3 prevVel = player.getDeltaMovement();
        double vy = prevVel.y;
        if (player.isInWater()) {
            vy = action.jump() ? 0.18 : Math.max(-0.08, vy - 0.02);
            moveX *= 0.65;
            moveZ *= 0.65;
        } else if (action.jump() && player.onGround()) {
            vy = 0.42;
            player.setOnGround(false);
        } else if (!player.onGround()) {
            vy = Math.max(-3.0, (vy - 0.08) * 0.98);
        } else {
            vy = -0.04;
        }

        final double nextX = player.getX() + moveX;
        final double nextZ = player.getZ() + moveZ;
        final int targetCx = chunkCoord(nextX);
        final int targetCz = chunkCoord(nextZ);

        // Guard Folia region boundary: never step synchronously into a chunk owned by another region (F-001, S-005).
        if (!TickThread.isTickThreadFor(level, targetCx, targetCz)) {
            final World world = level.getWorld();
            if (world != null) {
                player.getBukkitEntity().teleportAsync(
                    new Location(world, nextX, player.getY(), nextZ, player.getYRot(), player.getXRot())
                );
            }
            return true;
        }
        if (level.getChunkIfLoadedImmediately(targetCx, targetCz) == null) {
            return false;
        }

        final double oldX = player.getX();
        final double oldY = player.getY();
        final double oldZ = player.getZ();

        final Vec3 vel = new Vec3(moveX, vy, moveZ);
        player.setDeltaMovement(vel);
        player.move(MoverType.SELF, vel);
        if (player.horizontalCollision && player.onGround() && (Math.abs(moveX) > 0.01 || Math.abs(moveZ) > 0.01)) {
            // Auto-step / jump over 1-block terrain ledges cleanly
            player.setDeltaMovement(moveX * 0.6, 0.42, moveZ * 0.6);
            player.move(MoverType.SELF, new Vec3(moveX * 0.6, 0.42, moveZ * 0.6));
        }
        player.checkMovementStatistics(player.getX() - oldX, player.getY() - oldY, player.getZ() - oldZ);
        syncPositionToHandle(handle, player);
        return true;
    }

    private static boolean areBlockAndNeighborsOwnedAndLoaded(final ServerLevel level, final BlockPos pos) {
        final int x = pos.getX();
        final int z = pos.getZ();
        final int cx = x >> 4;
        final int cz = z >> 4;
        if (!TickThread.isTickThreadFor(level, cx, cz) || level.getChunkIfLoadedImmediately(cx, cz) == null) {
            return false;
        }
        final int minCx = (x - 1) >> 4;
        final int maxCx = (x + 1) >> 4;
        final int minCz = (z - 1) >> 4;
        final int maxCz = (z + 1) >> 4;
        for (int ncx = minCx; ncx <= maxCx; ncx++) {
            for (int ncz = minCz; ncz <= maxCz; ncz++) {
                if ((ncx != cx || ncz != cz)
                    && (!TickThread.isTickThreadFor(level, ncx, ncz) || level.getChunkIfLoadedImmediately(ncx, ncz) == null)) {
                    return false;
                }
            }
        }
        return true;
    }

    static long miningMaxGapTicks(final long tickBudget) {
        return Math.max(12L, Math.max(1L, tickBudget) * 3L);
    }

    static float advanceMiningProgress(
        final float currentProgress,
        final float perTickProgress,
        final long elapsedTicks
    ) {
        final float safeCurrent = Math.max(0.0f, currentProgress);
        final float safePerTick = Math.max(0.0f, perTickProgress);
        final long safeElapsed = Math.max(1L, elapsedTicks);
        return safeCurrent + safePerTick * safeElapsed;
    }

    static int miningCrackStage(final float progress) {
        if (progress <= 0.0f) {
            return 0;
        }
        return Math.min(9, Math.max(0, (int) (progress * 10.0f)));
    }

    /**
     * Advances a session's vanilla block-mining progress for one controller swing and returns whether
     * the block reached completion ({@code progress >= 1.0f}).
     */
    static boolean stepMiningSession(
        final @Nullable LoopbackBotSession session,
        final @Nullable ServerPlayer player,
        final ServerLevel level,
        final BlockPos pos,
        final float perTickProgress,
        final long nowTick,
        final int tickBudget
    ) {
        final int safeBudget = Math.max(1, tickBudget);
        final long maxGap = miningMaxGapTicks(safeBudget);
        final boolean continuing = session != null
            && session.miningLevel == level
            && pos.equals(session.miningPos)
            && session.lastMineGameTick != Long.MIN_VALUE
            && (nowTick - session.lastMineGameTick) >= 0L
            && (nowTick - session.lastMineGameTick) <= maxGap;
        if (!continuing && session != null) {
            session.clearMiningProgress(player, player != null);
            session.miningLevel = level;
            session.miningPos = pos.immutable();
        }
        final long elapsed = continuing
            ? Math.max(1L, Math.min(safeBudget, nowTick - session.lastMineGameTick))
            : safeBudget;
        final float nextProgress;
        if (session != null) {
            nextProgress = advanceMiningProgress(session.miningProgress, perTickProgress, elapsed);
            session.miningProgress = nextProgress;
            session.miningSwingCount++;
            session.lastMineGameTick = nowTick;
            session.lastMiningTickBudget = safeBudget;
        } else {
            nextProgress = advanceMiningProgress(0.0f, perTickProgress, elapsed);
        }
        if (nextProgress >= 1.0f) {
            if (session != null) {
                session.lastCompletedBreakSwings = Math.max(1, session.miningSwingCount);
                session.clearMiningProgress(player, player != null);
            }
            return true;
        }
        return false;
    }

    private static boolean applyBreakBlock(
        final @Nullable LoopbackBotSession session,
        final ServerPlayer player,
        final SyntheticPlayerAction action,
        final int tickBudget
    ) {
        final ServerLevel level = player.level();
        final BlockPos pos = new BlockPos(action.blockX(), action.blockY(), action.blockZ());
        if (!areBlockAndNeighborsOwnedAndLoaded(level, pos)) {
            return false;
        }
        final double dx = (pos.getX() + 0.5) - player.getX();
        final double dy = (pos.getY() + 0.5) - player.getEyeY();
        final double dz = (pos.getZ() + 0.5) - player.getZ();
        if (dx * dx + dy * dy + dz * dz > MAX_INTERACT_REACH_SQ) {
            return false;
        }
        final BlockState state = level.getBlockState(pos);
        if (state.isAir() || state.getDestroySpeed(level, pos) < 0.0f) {
            return false;
        }
        final float perTick = state.getDestroyProgress(player, level, pos);
        final long nowTick = level.getGameTime();
        final boolean completed = stepMiningSession(session, player, level, pos, perTick, nowTick, tickBudget);
        player.getBukkitEntity().swingMainHand();
        if (completed) {
            return player.gameMode.destroyBlock(pos);
        }
        if (session != null) {
            final int stage = miningCrackStage(session.miningProgress);
            if (stage != session.lastCrackStage) {
                level.destroyBlockProgress(player.getId(), pos, stage);
                session.lastCrackStage = stage;
            }
        }
        return false;
    }

    private static boolean applyUseOnBlock(final ServerPlayer player, final SyntheticPlayerAction action) {
        final ServerLevel level = player.level();
        final BlockPos pos = new BlockPos(action.blockX(), action.blockY(), action.blockZ());
        final Direction face = DIRECTIONS_BY_ORDINAL[action.faceOrdinal()];
        if (!areBlockAndNeighborsOwnedAndLoaded(level, pos)
            || !areBlockAndNeighborsOwnedAndLoaded(level, pos.relative(face))) {
            return false;
        }
        final double dx = (pos.getX() + 0.5) - player.getX();
        final double dy = (pos.getY() + 0.5) - player.getEyeY();
        final double dz = (pos.getZ() + 0.5) - player.getZ();
        if (dx * dx + dy * dy + dz * dz > MAX_INTERACT_REACH_SQ) {
            return false;
        }
        final Vec3 hitLoc = Vec3.atCenterOf(pos).add(
            face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5
        );
        final BlockHitResult hit = new BlockHitResult(hitLoc, face, pos, false);
        player.getBukkitEntity().swingMainHand();
        return player.gameMode.useItemOn(
            player, level, player.getMainHandItem(), InteractionHand.MAIN_HAND, hit
        ).consumesAction();
    }

    private static boolean applyInteractEntity(final ServerPlayer player, final SyntheticPlayerAction action) {
        final ServerLevel level = player.level();
        final Entity target = level.getEntity(action.targetEntityId());
        if (target == null || target == player || !target.isAlive() || !TickThread.isTickThreadFor(target)) {
            return false;
        }
        if (target.distanceToSqr(player) > MAX_INTERACT_REACH_SQ) {
            return false;
        }
        player.getBukkitEntity().swingMainHand();
        return player.interactOn(target, InteractionHand.MAIN_HAND, Vec3.ZERO).consumesAction();
    }

    private static boolean applySelectSlot(final ServerPlayer player, final SyntheticPlayerAction action) {
        final Inventory inv = player.getInventory();
        if (action.hotbarSlot() >= 0 && action.hotbarSlot() <= 8) {
            inv.setSelectedSlot(action.hotbarSlot());
            return true;
        }
        final String targetKey = normalizeItemKey(action.textArg());
        if (targetKey.isEmpty()) {
            return false;
        }
        for (int slot = 0; slot < inv.getContainerSize(); slot++) {
            final ItemStack stack = inv.getItem(slot);
            if (stack.isEmpty()) {
                continue;
            }
            final String key = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            if (key.equals(targetKey)) {
                if (slot < 9) {
                    inv.setSelectedSlot(slot);
                } else {
                    final int hotbar = inv.getSelectedSlot();
                    final ItemStack prev = inv.getItem(hotbar);
                    inv.setItem(hotbar, stack);
                    inv.setItem(slot, prev);
                }
                return true;
            }
        }
        return false;
    }

    private static boolean applySurvivalCraft(final ServerPlayer player, final String recipeKey) {
        final SyntheticSurvivalRecipes.Recipe recipe = SyntheticSurvivalRecipes.lookup(recipeKey);
        if (recipe == null) {
            return false;
        }
        final Identifier outId = Identifier.tryParse(recipe.outputItemKey());
        if (outId == null || !BuiltInRegistries.ITEM.containsKey(outId)) {
            return false;
        }
        final Inventory inv = player.getInventory();
        final int size = inv.getContainerSize();
        // Verify all required survival ingredients are present before mutating inventory
        for (final SyntheticSurvivalRecipes.Ingredient ing : recipe.ingredients()) {
            int available = 0;
            for (int slot = 0; slot < size; slot++) {
                final ItemStack stack = inv.getItem(slot);
                if (!stack.isEmpty() && ing.matchesItemKey(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString())) {
                    available += stack.getCount();
                    if (available >= ing.count()) {
                        break;
                    }
                }
            }
            if (available < ing.count()) {
                return false;
            }
        }
        // Consume exact ingredients
        for (final SyntheticSurvivalRecipes.Ingredient ing : recipe.ingredients()) {
            int remaining = ing.count();
            for (int slot = 0; slot < size && remaining > 0; slot++) {
                final ItemStack stack = inv.getItem(slot);
                if (!stack.isEmpty() && ing.matchesItemKey(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString())) {
                    final int take = Math.min(remaining, stack.getCount());
                    stack.shrink(take);
                    if (stack.isEmpty()) {
                        inv.setItem(slot, ItemStack.EMPTY);
                    }
                    remaining -= take;
                }
            }
        }
        final Item outItem = BuiltInRegistries.ITEM.getValue(outId);
        final ItemStack outStack = new ItemStack(outItem, recipe.outputCount());
        if (!inv.add(outStack) && !outStack.isEmpty()) {
            player.spawnAtLocation(player.level(), outStack);
        }
        return true;
    }

    private static boolean applyEat(final ServerPlayer player) {
        if (!player.getFoodData().needsFood() && player.getHealth() >= player.getMaxHealth()) {
            return false;
        }
        final Inventory inv = player.getInventory();
        final int selected = inv.getSelectedSlot();
        if (tryConsumeFoodSlot(player, inv, selected)) {
            return true;
        }
        for (int slot = 0; slot < inv.getContainerSize(); slot++) {
            if (slot != selected && tryConsumeFoodSlot(player, inv, slot)) {
                return true;
            }
        }
        return false;
    }

    private static boolean tryConsumeFoodSlot(
        final ServerPlayer player,
        final Inventory inv,
        final int slot
    ) {
        final ItemStack stack = inv.getItem(slot);
        if (stack.isEmpty()) {
            return false;
        }
        final FoodProperties food = stack.get(DataComponents.FOOD);
        if (food == null) {
            return false;
        }
        final ItemStack one = stack.copyWithCount(1);
        stack.shrink(1);
        if (stack.isEmpty()) {
            inv.setItem(slot, ItemStack.EMPTY);
        }
        player.getFoodData().eat(food, one, player);
        return true;
    }

    private static String normalizeItemKey(final String raw) {
        final String trimmed = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (trimmed.isEmpty()) {
            return "";
        }
        return trimmed.contains(":") ? trimmed : "minecraft:" + trimmed;
    }

    private static void syncPositionToHandle(final SyntheticPlayerHandle handle, final ServerPlayer player) {
        final World world = player.level().getWorld();
        final String worldName = world != null ? world.getName() : handle.positionSnapshot().worldName();
        handle.updatePosition(new SyntheticPlayerHandle.PositionSnapshot(
            worldName,
            player.getX(),
            player.getY(),
            player.getZ(),
            player.getYRot(),
            player.getXRot()
        ));
    }

    @Override
    public void onTeleport(
        final SyntheticPlayerHandle handle,
        final SyntheticPlayerHandle.PositionSnapshot target
    ) {
        Objects.requireNonNull(handle, "handle");
        Objects.requireNonNull(target, "target");
        final SyntheticPlayerHandle.PositionSnapshot prev = this.attachedPositions.put(handle.uuid(), target);
        final LoopbackBotSession session = this.liveSessions.get(handle.uuid());
        if (session != null && Bukkit.getServer() != null) {
            final World targetWorld = Bukkit.getWorld(target.worldName());
            if (targetWorld != null) {
                session.player.getBukkitEntity().teleportAsync(
                    new Location(targetWorld, target.x(), target.y(), target.z(), target.yaw(), target.pitch())
                );
            }
            return;
        }
        if (handle.isChunkLoadingAllowed()) {
            if (prev != null && (chunkCoord(prev.x()) != chunkCoord(target.x())
                || chunkCoord(prev.z()) != chunkCoord(target.z())
                || !prev.worldName().equals(target.worldName()))) {
                updateChunkForceLoad(prev, false);
            }
            updateChunkForceLoad(target, true);
        }
    }

    @Override
    public void onRepeatingActionChanged(
        final SyntheticPlayerHandle handle,
        final SyntheticPlayerAction.Kind kind,
        final @Nullable SyntheticPlayerAction action
    ) {
        Objects.requireNonNull(handle, "handle");
        Objects.requireNonNull(kind, "kind");
        cancelRepeatingToken(handle.uuid(), kind);
        if (action == null || !action.isRepeating() || !handle.isActive()) {
            return;
        }
        final LoopbackBotSession session = this.liveSessions.get(handle.uuid());
        if (session == null || session.detached.get()) {
            return;
        }
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        this.repeatingCancellations
            .computeIfAbsent(handle.uuid(), ignored -> new ConcurrentHashMap<>())
            .put(kind, cancelled);
        scheduleNextRepeatingTick(handle, session, action, action.effectiveIntervalTicks(), cancelled);
    }

    @Override
    public void onStopAllRepeatingActions(final SyntheticPlayerHandle handle) {
        Objects.requireNonNull(handle, "handle");
        cancelAllRepeatingTokens(handle.uuid());
    }

    @Override
    public void onControllerChanged(
        final SyntheticPlayerHandle handle,
        final @Nullable SyntheticPlayerController controller
    ) {
        Objects.requireNonNull(handle, "handle");
        cancelControllerToken(handle.uuid());
        if (controller == null || !handle.isActive()) {
            return;
        }
        final LoopbackBotSession session = this.liveSessions.get(handle.uuid());
        if (session == null || session.detached.get()) {
            return;
        }
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        this.controllerCancellations.put(handle.uuid(), cancelled);
        scheduleNextControllerTick(handle, session, controller, Math.max(1, controller.tickInterval()), cancelled);
    }

    private void cancelControllerToken(final UUID botUuid) {
        final AtomicBoolean prev = this.controllerCancellations.remove(botUuid);
        if (prev != null) {
            prev.set(true);
        }
    }

    private void scheduleNextControllerTick(
        final SyntheticPlayerHandle handle,
        final LoopbackBotSession session,
        final SyntheticPlayerController controller,
        final int intervalTicks,
        final AtomicBoolean cancelled
    ) {
        if (cancelled.get() || !handle.isActive() || session.detached.get()) {
            return;
        }
        final long delay = Math.max(1L, intervalTicks);
        final boolean scheduled = session.player.getBukkitEntity().taskScheduler.schedule(
            entity -> {
                if (cancelled.get() || !handle.isActive() || session.detached.get()) {
                    return;
                }
                if (entity instanceof ServerPlayer currentPlayer && TickThread.isTickThreadFor(currentPlayer)) {
                    if (currentPlayer.isAlive()) {
                        ensureSyntheticClientLoadedOnRegionThread(currentPlayer);
                    } else {
                        session.clearMiningProgress(currentPlayer, true);
                    }
                    syncPositionToHandle(handle, currentPlayer);
                    try {
                        final SyntheticPlayerObservation obs = sampleObservation(currentPlayer, controller);
                        final int tickBudget = Math.max(1, intervalTicks);
                        controller.onRegionTick(handle, obs, action -> {
                            if (cancelled.get() || !handle.isActive() || action == null) {
                                return false;
                            }
                            handle.applyActionDirectly(action);
                            return executeActionOnPlayer(handle, session, currentPlayer, action, tickBudget);
                        });
                        handle.recordControllerTick();
                    } catch (final Throwable t) {
                        if (t instanceof Error err) {
                            throw err;
                        }
                        handle.recordActionFailure();
                        LOGGER.warn("[GoldLeaf-Bot S-004] Controller error for '{}'", handle.name(), t);
                    }
                    scheduleNextControllerTick(handle, session, controller, intervalTicks, cancelled);
                }
            },
            retired -> cancelled.set(true),
            delay
        );
        if (!scheduled) {
            cancelled.set(true);
        }
    }

    /**
     * Samples a zero-world-reference {@link SyntheticPlayerObservation} strictly from loaded chunks
     * on the owning Folia region thread ({@code F-001}..{@code F-003}, {@code S-005}).
     */
    private static SyntheticPlayerObservation sampleObservation(
        final ServerPlayer player,
        final SyntheticPlayerController controller
    ) {
        final ServerLevel level = player.level();
        final World bukkitWorld = level.getWorld();
        final String worldName = bukkitWorld != null ? bukkitWorld.getName() : "world";

        final Inventory inv = player.getInventory();
        final Map<String, Integer> invCounts = new HashMap<>();
        for (int slot = 0; slot < inv.getContainerSize(); slot++) {
            final ItemStack stack = inv.getItem(slot);
            if (!stack.isEmpty()) {
                final String key = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                invCounts.merge(key, stack.getCount(), Integer::sum);
            }
        }

        final double scanRadius = Math.max(0.0, Math.min(32.0, controller.entityScanRadius()));
        final List<SyntheticPlayerObservation.NearbyEntity> nearby = new ArrayList<>();
        if (scanRadius > 0.0) {
            final AABB box = player.getBoundingBox().inflate(scanRadius, Math.min(8.0, scanRadius), scanRadius);
            final List<Entity> entities;
            if (TickThread.isTickThreadFor(level, box)) {
                entities = level.getEntities(
                    player,
                    box,
                    entity -> entity.isAlive() && TickThread.isTickThreadFor(entity)
                );
            } else {
                // Zero-clamping lock-free read-only snapshot across region/virtual seams (goldleaf-ADR-061).
                entities = new ArrayList<>();
                ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel) level)
                    .moonrise$getEntityLookup()
                    .paper$getReadOnlyEntitiesSnapshot(player, box, entities, Entity::isAlive);
            }
            for (final Entity entity : entities) {
                if (nearby.size() >= MAX_OBSERVED_ENTITIES) {
                    break;
                }
                final String typeKey = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
                final float hp = entity instanceof LivingEntity living ? living.getHealth() : 0.0f;
                final boolean hostile = entity instanceof Enemy;
                final boolean baby = entity instanceof AgeableMob ageable && ageable.isBaby();
                final boolean itemDrop = entity instanceof ItemEntity;
                String itemKey = "";
                if (entity instanceof ItemEntity drop) {
                    final ItemStack dropStack = drop.getItem();
                    if (dropStack != null && !dropStack.isEmpty()) {
                        itemKey = BuiltInRegistries.ITEM.getKey(dropStack.getItem()).toString();
                    }
                }
                nearby.add(new SyntheticPlayerObservation.NearbyEntity(
                    entity.getId(),
                    typeKey,
                    entity.getX() - player.getX(),
                    entity.getY() - player.getY(),
                    entity.getZ() - player.getZ(),
                    hp,
                    hostile,
                    baby,
                    itemDrop,
                    itemKey
                ));
            }
        }

        final SyntheticPlayerObservation.VisibleVoxelPatch patch =
            controller.needsVisibleVoxelPatch() ? sampleVisibleVoxelPatch(player, level) : null;

        final Vec3 vel = player.getDeltaMovement();
        return new SyntheticPlayerObservation(
            level.getGameTime(),
            worldName,
            player.getX(),
            player.getY(),
            player.getZ(),
            player.getYRot(),
            player.getXRot(),
            vel.x,
            vel.y,
            vel.z,
            player.onGround(),
            player.isInWater(),
            player.getHealth(),
            player.getFoodData().getFoodLevel(),
            player.getFoodData().getSaturationLevel(),
            player.experienceLevel,
            player.totalExperience,
            inv.getSelectedSlot(),
            player.getArmorValue(),
            bukkitWorld != null ? (int) (bukkitWorld.getTime() % 24_000L) : 0,
            level.isRaining(),
            invCounts,
            nearby,
            patch
        );
    }

    private static SyntheticPlayerObservation.VisibleVoxelPatch sampleVisibleVoxelPatch(
        final ServerPlayer player,
        final ServerLevel level
    ) {
        final int sy = SyntheticPlayerObservation.DEFAULT_PATCH_Y;
        final int sx = SyntheticPlayerObservation.DEFAULT_PATCH_X;
        final int sz = SyntheticPlayerObservation.DEFAULT_PATCH_Z;
        final int total = sy * sx * sz;
        final byte[] rawBlocks = new byte[total];
        final byte[] rawLight = new byte[total];
        final byte[] rawSky = new byte[total];
        final boolean[] rawTransparent = new boolean[total];

        final int baseX = (int) Math.floor(player.getX());
        final int baseY = (int) Math.floor(player.getY());
        final int baseZ = (int) Math.floor(player.getZ());
        final int halfY = sy / 2;
        final int halfX = sx / 2;
        final int halfZ = sz / 2;
        final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (int dy = 0; dy < sy; dy++) {
            final int wy = baseY + (dy - halfY);
            for (int dx = 0; dx < sx; dx++) {
                final int wx = baseX + (dx - halfX);
                final int cx = wx >> 4;
                for (int dz = 0; dz < sz; dz++) {
                    final int wz = baseZ + (dz - halfZ);
                    final int cz = wz >> 4;
                    final int idx = (dy * sx + dx) * sz + dz;
                    if (!TickThread.isTickThreadFor(level, cx, cz)) {
                        rawBlocks[idx] = SyntheticPlayerObservation.VOXEL_OCCLUDED;
                        continue;
                    }
                    final ChunkAccess chunk = level.getChunkIfLoadedImmediately(cx, cz);
                    if (chunk == null) {
                        rawBlocks[idx] = SyntheticPlayerObservation.VOXEL_OCCLUDED;
                        continue;
                    }
                    cursor.set(wx, wy, wz);
                    final BlockState state = chunk.getBlockState(cursor);
                    rawBlocks[idx] = classifyVoxel(state);
                    rawTransparent[idx] = !state.canOcclude();
                    final int blockLight = level.getBrightness(LightLayer.BLOCK, cursor);
                    final int skyLight = level.getBrightness(LightLayer.SKY, cursor);
                    rawLight[idx] = (byte) Math.max(blockLight, skyLight);
                    rawSky[idx] = (byte) (skyLight >= 12 ? 1 : 0);
                }
            }
        }
        return SyntheticPlayerObservation.VisibleVoxelPatch.fromRawWindow(
            sy, sx, sz, rawBlocks, rawLight, rawSky, rawTransparent
        );
    }

    private static byte classifyVoxel(final BlockState state) {
        if (state.isAir()) {
            return SyntheticPlayerObservation.VOXEL_AIR;
        }
        final Block block = state.getBlock();
        if (block == Blocks.WATER) {
            return SyntheticPlayerObservation.VOXEL_WATER;
        }
        if (block == Blocks.LAVA || block == Blocks.FIRE || block == Blocks.SOUL_FIRE) {
            return SyntheticPlayerObservation.VOXEL_HAZARD_LAVA;
        }
        if (block == Blocks.TORCH || block == Blocks.WALL_TORCH || block == Blocks.LANTERN || block == Blocks.GLOWSTONE) {
            return SyntheticPlayerObservation.VOXEL_TORCH_LIGHT;
        }
        if (block == Blocks.COAL_ORE || block == Blocks.DEEPSLATE_COAL_ORE) {
            return SyntheticPlayerObservation.VOXEL_COAL_ORE;
        }
        if (block == Blocks.IRON_ORE || block == Blocks.DEEPSLATE_IRON_ORE) {
            return SyntheticPlayerObservation.VOXEL_IRON_ORE;
        }
        if (block == Blocks.DIAMOND_ORE || block == Blocks.DEEPSLATE_DIAMOND_ORE) {
            return SyntheticPlayerObservation.VOXEL_DIAMOND_ORE;
        }
        if (block == Blocks.CRAFTING_TABLE || block == Blocks.FURNACE || block == Blocks.BLAST_FURNACE
            || block == Blocks.ENCHANTING_TABLE || block == Blocks.ANVIL || block == Blocks.BOOKSHELF) {
            return SyntheticPlayerObservation.VOXEL_CRAFT_WORKSTATION;
        }
        if (block == Blocks.CHEST || block == Blocks.TRAPPED_CHEST || block == Blocks.BARREL) {
            return SyntheticPlayerObservation.VOXEL_CHEST_STORAGE;
        }
        if (block == Blocks.HOPPER || block == Blocks.PISTON || block == Blocks.STICKY_PISTON
            || block == Blocks.OBSERVER || block == Blocks.REDSTONE_WIRE || block == Blocks.LEVER) {
            return SyntheticPlayerObservation.VOXEL_REDSTONE_MECH;
        }
        if (block == Blocks.FARMLAND || block == Blocks.WHEAT || block == Blocks.CARROTS
            || block == Blocks.POTATOES || block == Blocks.SUGAR_CANE) {
            return SyntheticPlayerObservation.VOXEL_FARMLAND_CROP;
        }
        if (block == Blocks.GRASS_BLOCK || block == Blocks.DIRT || block == Blocks.SAND || block == Blocks.GRAVEL) {
            return SyntheticPlayerObservation.VOXEL_DIRT_GRASS;
        }
        if (block == Blocks.STONE || block == Blocks.COBBLESTONE || block == Blocks.DEEPSLATE
            || block == Blocks.COBBLED_DEEPSLATE) {
            return SyntheticPlayerObservation.VOXEL_STONE;
        }
        final String path = BuiltInRegistries.BLOCK.getKey(block).getPath();
        if (path.endsWith("_log") || path.endsWith("_stem") || path.endsWith("_wood")) {
            return SyntheticPlayerObservation.VOXEL_WOOD_LOG;
        }
        if (path.endsWith("_leaves")) {
            return SyntheticPlayerObservation.VOXEL_LEAVES;
        }
        if (path.contains("fence") || path.contains("door") || path.contains("gate")) {
            return SyntheticPlayerObservation.VOXEL_FENCE_DOOR;
        }
        return SyntheticPlayerObservation.VOXEL_OTHER_SOLID;
    }

    private void cancelRepeatingToken(final UUID botUuid, final SyntheticPlayerAction.Kind kind) {
        final ConcurrentHashMap<SyntheticPlayerAction.Kind, AtomicBoolean> byKind =
            this.repeatingCancellations.get(botUuid);
        if (byKind == null) {
            return;
        }
        final AtomicBoolean prev = byKind.remove(kind);
        if (prev != null) {
            prev.set(true);
        }
        if (byKind.isEmpty()) {
            this.repeatingCancellations.remove(botUuid, byKind);
        }
    }

    private void cancelAllRepeatingTokens(final UUID botUuid) {
        final ConcurrentHashMap<SyntheticPlayerAction.Kind, AtomicBoolean> byKind =
            this.repeatingCancellations.remove(botUuid);
        if (byKind == null) {
            return;
        }
        for (final AtomicBoolean token : byKind.values()) {
            token.set(true);
        }
        byKind.clear();
    }

    private void scheduleNextRepeatingTick(
        final SyntheticPlayerHandle handle,
        final LoopbackBotSession session,
        final SyntheticPlayerAction action,
        final int intervalTicks,
        final AtomicBoolean cancelled
    ) {
        if (cancelled.get() || !handle.isActive() || session.detached.get()) {
            return;
        }
        final long delay = Math.max(1L, intervalTicks);
        final boolean scheduled = session.player.getBukkitEntity().taskScheduler.schedule(
            entity -> {
                if (cancelled.get() || !handle.isActive() || session.detached.get()) {
                    return;
                }
                if (entity instanceof ServerPlayer currentPlayer && TickThread.isTickThreadFor(currentPlayer)) {
                    executeActionOnPlayer(handle, session, currentPlayer, action, Math.max(1, intervalTicks));
                    handle.recordRepeatingActionExecution();
                    scheduleNextRepeatingTick(handle, session, action, intervalTicks, cancelled);
                }
            },
            retired -> cancelled.set(true),
            delay
        );
        if (!scheduled) {
            cancelled.set(true);
        }
    }

    @Override
    public void onDetach(final SyntheticPlayerHandle handle) {
        Objects.requireNonNull(handle, "handle");
        cancelControllerToken(handle.uuid());
        cancelAllRepeatingTokens(handle.uuid());
        final SyntheticPlayerHandle.PositionSnapshot prev = this.attachedPositions.remove(handle.uuid());
        final LoopbackBotSession session = this.liveSessions.remove(handle.uuid());
        final MinecraftServer server = MinecraftServer.getServer();
        if (session != null && server != null) {
            session.disconnect(server);
            return;
        }
        if (handle.isChunkLoadingAllowed() && prev != null) {
            updateChunkForceLoad(prev, false);
        }
    }

    public int activeLiveRepeatingTaskCount() {
        int total = 0;
        for (final ConcurrentHashMap<SyntheticPlayerAction.Kind, AtomicBoolean> byKind : this.repeatingCancellations.values()) {
            for (final AtomicBoolean token : byKind.values()) {
                if (!token.get()) {
                    total++;
                }
            }
        }
        return total;
    }

    public int activeLiveControllerCount() {
        int total = 0;
        for (final AtomicBoolean cancelled : this.controllerCancellations.values()) {
            if (!cancelled.get()) {
                total++;
            }
        }
        return total;
    }

    public int liveChunkLoaderCount() {
        int total = 0;
        for (final LoopbackBotSession session : this.liveSessions.values()) {
            if (!session.detached.get()
                && ((ChunkSystemServerPlayer) session.player).moonrise$getChunkLoader() != null) {
                total++;
            }
        }
        return total;
    }

    public int attachedCount() {
        return this.attachedPositions.size();
    }

    public int liveNmsSessionCount() {
        return this.liveSessions.size();
    }

    public @Nullable ServerPlayer getServerPlayer(final UUID syntheticUuid) {
        final LoopbackBotSession session = syntheticUuid == null ? null : this.liveSessions.get(syntheticUuid);
        return session != null ? session.player : null;
    }

    /**
     * Returns the active multi-tick mining target for {@code botUuid} on its owning region thread,
     * or {@code null} if the bot is idle, detached, off-region, changed dimension, or exceeded the
     * mining continuity gap.
     */
    public @Nullable BlockPos activeMiningTarget(final UUID botUuid) {
        if (botUuid == null) {
            return null;
        }
        final LoopbackBotSession session = this.liveSessions.get(botUuid);
        if (session == null || session.detached.get() || !TickThread.isTickThreadFor(session.player)) {
            return null;
        }
        final ServerLevel currentLevel = session.player.level();
        if (session.miningPos == null
            || session.miningLevel != currentLevel
            || session.lastMineGameTick == Long.MIN_VALUE) {
            return null;
        }
        final long elapsed = currentLevel.getGameTime() - session.lastMineGameTick;
        final long maxGap = miningMaxGapTicks(session.lastMiningTickBudget);
        if (elapsed < 0L || elapsed > maxGap) {
            return null;
        }
        return session.miningPos;
    }

    /**
     * Returns whether {@code botUuid} currently has an active in-progress multi-tick block break.
     */
    public boolean isActivelyMining(final UUID botUuid) {
        return activeMiningTarget(botUuid) != null;
    }

    /**
     * Returns the number of controller swings taken by {@code botUuid}'s most recently completed
     * block break ({@code 0} if none completed yet or off-region/detached).
     */
    public int lastBreakSwingCount(final UUID botUuid) {
        if (botUuid == null) {
            return 0;
        }
        final LoopbackBotSession session = this.liveSessions.get(botUuid);
        if (session == null || session.detached.get() || !TickThread.isTickThreadFor(session.player)) {
            return 0;
        }
        return session.lastCompletedBreakSwings;
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private void attachLoopbackServerPlayer(
        final SyntheticPlayerHandle handle,
        final SyntheticPlayerHandle.PositionSnapshot pos
    ) {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null || Bukkit.getServer() == null || server.getPlayerList() == null) {
            return;
        }
        final World world = Bukkit.getWorld(pos.worldName());
        if (world == null) {
            throw new IllegalStateException("Unknown world for synthetic player attach: " + pos.worldName());
        }
        final ServerLevel level = ((org.bukkit.craftbukkit.CraftWorld) world).getHandle();
        final int cx = chunkCoord(pos.x());
        final int cz = chunkCoord(pos.z());
        if (!TickThread.isTickThreadFor(level, cx, cz)) {
            throw new IllegalStateException(
                "Synthetic player attach invoked off owning region thread for " + pos.worldName() + " (" + cx + ", " + cz + ")"
            );
        }

        final GameProfile profile = new GameProfile(handle.uuid(), handle.name());
        final ClientInformation clientInfo = ClientInformation.createDefault();
        final ServerPlayer player = new ServerPlayer(server, level, profile, clientInfo);
        player.absSnapTo(pos.x(), pos.y(), pos.z(), pos.yaw(), pos.pitch());

        final Connection connection = new Connection(PacketFlow.SERVERBOUND);
        final EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addFirst("goldleaf_loopback_sink", new LoopbackOutboundSink());
        channel.pipeline().addLast("inbound_config", new UnconfiguredPipelineHandler.Inbound());
        connection.configurePacketHandler(channel.pipeline());
        connection.channel = channel;
        connection.address = new InetSocketAddress("127.0.0.1", 0);

        final CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);
        server.getPlayerList().placeNewPlayer(connection, player, cookie);
        // Install tail outbound sink AFTER placeNewPlayer so every Packet<?> short-circuits BEFORE
        // Netty ByteBuf serialization and ClientboundKeepAlivePacket echoes immediately (zero timeout kicks).
        if (channel.pipeline().get("goldleaf_loopback_tail_sink") == null) {
            channel.pipeline().addLast("goldleaf_loopback_tail_sink", new LoopbackOutboundSink(player));
        }
        if (!shouldRetainNativeChunkLoader(handle)) {
            // Detach chunk loader while isRealPlayer is still true so RegionizedPlayerChunkLoader#removePlayer
            // releases PlayerChunkLoaderData cleanly (S-002) before marking isRealPlayer = false.
            if (((ChunkSystemServerPlayer) player).moonrise$getChunkLoader() != null) {
                ((ChunkSystemServerLevel) level).moonrise$getPlayerChunkLoader().removePlayer(player);
            }
        }
        // Tag as synthetic and non-persistent so PlayerList#save skips disk I/O (S-005).
        player.paper$setSyntheticPlayer(true);
        if (shouldRetainNativeChunkLoader(handle)) {
            // Retain RegionizedPlayerChunkLoader eligibility when chunk loading is enabled (S-002).
            player.isRealPlayer = true;
        }
        player.getBukkitEntity().setPersistent(false);
        ensureSyntheticClientLoadedOnRegionThread(player);

        this.liveSessions.put(handle.uuid(), new LoopbackBotSession(player, connection, channel));
    }

    private static void ensureSyntheticClientLoadedOnRegionThread(final ServerPlayer player) {
        if (player.isChangingDimension()) {
            player.hasChangedDimension();
        }
        if (player.connection != null && !player.connection.hasClientLoaded()) {
            player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
        }
    }

    private static int chunkCoord(final double coord) {
        return ((int) Math.floor(coord)) >> 4;
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private static void updateChunkForceLoad(
        final SyntheticPlayerHandle.PositionSnapshot pos,
        final boolean forceLoaded
    ) {
        try {
            final MinecraftServer server = MinecraftServer.getServer();
            if (server == null) {
                return;
            }
            final int cx = chunkCoord(pos.x());
            final int cz = chunkCoord(pos.z());
            for (final ServerLevel level : server.getAllLevels()) {
                if (level.getWorld() != null && pos.worldName().equals(level.getWorld().getName())) {
                    if (TickThread.isTickThreadFor(level, cx, cz)) {
                        level.setChunkForced(cx, cz, forceLoaded);
                    } else {
                        LOGGER.warn(
                            "[GoldLeaf-Bot S-002] Skipped chunk force-load update (forceLoaded={}) at {} ({}, {}) off owning region thread",
                            forceLoaded,
                            pos.worldName(),
                            cx,
                            cz
                        );
                    }
                    return;
                }
            }
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("Failed updating synthetic player chunk force-load at {} ({}, {})",
                pos.worldName(), chunkCoord(pos.x()), chunkCoord(pos.z()), t);
        }
    }
}
