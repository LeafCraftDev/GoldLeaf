package dev.leafcraft.goldleaf.bot;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.authlib.GameProfile;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.network.Connection;
import net.minecraft.network.UnconfiguredPipelineHandler;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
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
 * <p>Routes synthetic player spawns, actions, teleports, and despawns onto the target chunk's
 * owning Folia region thread ({@code F-001}..{@code F-003}, {@code S-005}). On a live server, each
 * synthetic player attaches a real NMS {@link ServerPlayer} backed by a zero-socket Netty
 * {@link EmbeddedChannel} loopback ({@code isRealPlayer = false}) with an outbound discard sink and
 * clean {@code S-002} teardown on despawn, owner disconnect, or shutdown.</p>
 *
 * @governedBy goldleaf-ADR-015
 * @trace REQ-RTP-S-002, REQ-RTP-S-004, REQ-RTP-S-005
 */
public final class FoliaSyntheticPlayerBridge implements SyntheticPlayerService.RegionDispatcher,
    SyntheticPlayerService.LifecycleBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger(FoliaSyntheticPlayerBridge.class);

    private static final class LoopbackOutboundSink extends ChannelOutboundHandlerAdapter {
        @Override
        public void write(
            final ChannelHandlerContext ctx,
            final Object msg,
            final ChannelPromise promise
        ) {
            ReferenceCountUtil.release(msg);
            promise.setSuccess();
        }
    }

    private static final class LoopbackBotSession {
        final ServerPlayer player;
        final Connection connection;
        final EmbeddedChannel channel;
        final AtomicBoolean detached = new AtomicBoolean(false);

        LoopbackBotSession(
            final ServerPlayer player,
            final Connection connection,
            final EmbeddedChannel channel
        ) {
            this.player = player;
            this.connection = connection;
            this.channel = channel;
        }

        void disconnect(final MinecraftServer server) {
            if (!this.detached.compareAndSet(false, true)) {
                return;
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
            // During shutdown region ticks may have stopped; ensure PlayerList#remove still runs.
            if (!server.isRunning() || server.isStopped()) {
                try {
                    this.connection.handleDisconnection();
                } catch (final Throwable t) {
                    LOGGER.warn("[GoldLeaf-Bot S-002] Error finalizing shutdown disconnect for {}",
                        this.player.getScoreboardName(), t);
                }
            }
        }
    }

    private final ConcurrentHashMap<UUID, SyntheticPlayerHandle.PositionSnapshot> attachedPositions =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, LoopbackBotSession> liveSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ConcurrentHashMap<SyntheticPlayerAction.Kind, AtomicBoolean>>
        repeatingCancellations = new ConcurrentHashMap<>();

    public static void install(final SyntheticPlayerService service) {
        Objects.requireNonNull(service, "service");
        final FoliaSyntheticPlayerBridge bridge = new FoliaSyntheticPlayerBridge();
        service.setRegionDispatcher(bridge);
        service.setLifecycleBridge(bridge);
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
        if (handle.isChunkLoadingAllowed()) {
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
        final ServerPlayer player = session.player;
        if (!TickThread.isTickThreadFor(player)) {
            LOGGER.warn("[GoldLeaf-Bot F-001] Skipped action {} for '{}' off owning region thread",
                action.kind(), handle.name());
            return;
        }
        final SyntheticPlayerHandle.PositionSnapshot pos = handle.positionSnapshot();
        switch (action.kind()) {
            case LOOK -> {
                player.setYRot(action.yaw());
                player.setXRot(action.pitch());
                player.setYHeadRot(action.yaw());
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
            }
            case SNEAK -> player.setShiftKeyDown(action.continuous());
            case SPRINT -> player.setSprinting(action.continuous());
            case ATTACK -> {
                player.getBukkitEntity().swingMainHand();
                final Vec3 look = player.getLookAngle();
                final AABB box = player.getBoundingBox().expandTowards(look.scale(3.0)).inflate(1.0);
                final List<LivingEntity> candidates = player.level().getEntitiesOfClass(
                    LivingEntity.class,
                    box,
                    entity -> entity != player && entity.isAlive() && TickThread.isTickThreadFor(entity)
                );
                if (!candidates.isEmpty()) {
                    player.attack(candidates.get(0));
                }
            }
            case USE_ITEM -> {
                player.getBukkitEntity().swingMainHand();
                player.gameMode.useItem(player, player.level(), player.getMainHandItem(), InteractionHand.MAIN_HAND);
            }
            case DROP_STACK -> player.drop(true);
        }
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
                    onAction(handle, action);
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
        cancelAllRepeatingTokens(handle.uuid());
        final SyntheticPlayerHandle.PositionSnapshot prev = this.attachedPositions.remove(handle.uuid());
        final LoopbackBotSession session = this.liveSessions.remove(handle.uuid());
        final MinecraftServer server = MinecraftServer.getServer();
        if (session != null && server != null) {
            session.disconnect(server);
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
        player.isRealPlayer = false;

        this.liveSessions.put(handle.uuid(), new LoopbackBotSession(player, connection, channel));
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
