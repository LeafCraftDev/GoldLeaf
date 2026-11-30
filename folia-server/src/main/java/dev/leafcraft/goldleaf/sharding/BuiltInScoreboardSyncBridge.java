package dev.leafcraft.goldleaf.sharding;

import io.papermc.paper.sharding.ShardStateContributor;
import io.papermc.paper.sharding.ShardStateService;
import io.papermc.paper.threadedregions.RegionizedServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Built-in GoldLeaf bridge replicating vanilla {@link ServerScoreboard} score and team mutations
 * across shards via {@link ShardStateService} LSHD frame {@code 0x1B}
 * ({@code goldleaf-ADR-034}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Uses a thread-local {@link #APPLYING_INBOUND} guard to prevent echo loops and dispatches
 * inbound mutations onto the Folia global region scheduler ({@code S-005}).</p>
 */
public final class BuiltInScoreboardSyncBridge implements ServerScoreboard.ShardSyncHook, AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(BuiltInScoreboardSyncBridge.class);

    public static final String OWNER_ID = BuiltInShardingDataContributors.OWNER_ID;
    public static final String NAMESPACE = "goldleaf:scoreboard";

    static final byte OP_SCORE_SET = 1;
    static final byte OP_SCORE_REMOVE = 2;
    static final byte OP_TEAM_ADD = 3;
    static final byte OP_TEAM_REMOVE = 4;
    static final byte OP_TEAM_MEMBER_ADD = 5;
    static final byte OP_TEAM_MEMBER_REMOVE = 6;

    private static final ThreadLocal<Boolean> APPLYING_INBOUND = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private final ShardStateService stateService;
    private final Supplier<@Nullable ServerScoreboard> scoreboardSupplier;
    private final Consumer<Runnable> globalTaskDispatcher;
    private final AtomicLong versionSeq = new AtomicLong(1L);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ShardStateService.RegistrationHandle subscriptionHandle;

    public BuiltInScoreboardSyncBridge(
        final ShardStateService stateService,
        final Supplier<@Nullable ServerScoreboard> scoreboardSupplier,
        final Consumer<Runnable> globalTaskDispatcher
    ) {
        this.stateService = Objects.requireNonNull(stateService, "stateService");
        this.scoreboardSupplier = Objects.requireNonNull(scoreboardSupplier, "scoreboardSupplier");
        this.globalTaskDispatcher = Objects.requireNonNull(globalTaskDispatcher, "globalTaskDispatcher");
        this.subscriptionHandle = this.stateService.subscribeSharedState(
            OWNER_ID,
            NAMESPACE,
            this::onInboundSharedState
        );
    }

    /**
     * Attaches a live bridge to {@link ServerScoreboard} and {@code stateService}.
     */
    public static BuiltInScoreboardSyncBridge attachLive(final ShardStateService stateService) {
        final BuiltInScoreboardSyncBridge bridge = new BuiltInScoreboardSyncBridge(
            stateService,
            () -> {
                final MinecraftServer server = MinecraftServer.getServer();
                return server != null ? server.getScoreboard() : null;
            },
            task -> RegionizedServer.getInstance().addTask(task)
        );
        ServerScoreboard.setShardSyncHook(bridge);
        return bridge;
    }

    @Override
    public void onScoreChanged(final String ownerName, final String objectiveName, final int value) {
        if (shouldSkipOutbound()) {
            return;
        }
        publishDelta("score:" + objectiveName + ":" + ownerName, encodeScoreSet(ownerName, objectiveName, value));
    }

    @Override
    public void onPlayerScoreRemoved(final String ownerName, final String objectiveName) {
        if (shouldSkipOutbound()) {
            return;
        }
        publishDelta("score:" + objectiveName + ":" + ownerName, encodeScoreRemove(ownerName, objectiveName));
    }

    @Override
    public void onTeamAdded(final String teamName) {
        if (shouldSkipOutbound()) {
            return;
        }
        publishDelta("team:" + teamName, encodeTeamOp(OP_TEAM_ADD, teamName, ""));
    }

    @Override
    public void onTeamRemoved(final String teamName) {
        if (shouldSkipOutbound()) {
            return;
        }
        publishDelta("team:" + teamName, encodeTeamOp(OP_TEAM_REMOVE, teamName, ""));
    }

    @Override
    public void onPlayerAddedToTeam(final String playerName, final String teamName) {
        if (shouldSkipOutbound()) {
            return;
        }
        publishDelta("member:" + playerName, encodeTeamOp(OP_TEAM_MEMBER_ADD, teamName, playerName));
    }

    @Override
    public void onPlayerRemovedFromTeam(final String playerName, final String teamName) {
        if (shouldSkipOutbound()) {
            return;
        }
        publishDelta("member:" + playerName, encodeTeamOp(OP_TEAM_MEMBER_REMOVE, teamName, playerName));
    }

    private boolean shouldSkipOutbound() {
        return this.closed.get() || Boolean.TRUE.equals(APPLYING_INBOUND.get()) || !this.stateService.isShardingActive();
    }

    private void publishDelta(final String key, final byte[] payload) {
        if (payload.length == 0) {
            return;
        }
        this.stateService.publishSharedState(
            NAMESPACE,
            key,
            ShardStateContributor.PayloadFormat.FIELD_DELTA,
            this.versionSeq.getAndIncrement(),
            payload
        );
    }

    private void onInboundSharedState(final ShardStateService.SharedStateEntry entry) {
        if (this.closed.get()) {
            return;
        }
        if (this.stateService.localShardId().equals(entry.originShardId())) {
            return;
        }
        final byte[] payload = entry.payload();
        if (payload.length == 0) {
            return;
        }
        this.globalTaskDispatcher.accept(() -> applyInboundPayload(payload));
    }

    void applyInboundPayload(final byte[] payload) {
        if (this.closed.get()) {
            return;
        }
        final ServerScoreboard scoreboard = this.scoreboardSupplier.get();
        if (scoreboard == null) {
            return;
        }
        APPLYING_INBOUND.set(Boolean.TRUE);
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(payload))) {
            final byte op = dis.readByte();
            switch (op) {
                case OP_SCORE_SET -> {
                    final String ownerName = dis.readUTF();
                    final String objectiveName = dis.readUTF();
                    final int value = dis.readInt();
                    Objective objective = scoreboard.getObjective(objectiveName);
                    if (objective == null) {
                        objective = scoreboard.addObjective(
                            objectiveName,
                            ObjectiveCriteria.DUMMY,
                            Component.literal(objectiveName),
                            ObjectiveCriteria.RenderType.INTEGER,
                            false,
                            null
                        );
                    }
                    scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly(ownerName), objective).set(value);
                }
                case OP_SCORE_REMOVE -> {
                    final String ownerName = dis.readUTF();
                    final String objectiveName = dis.readUTF();
                    final Objective objective = scoreboard.getObjective(objectiveName);
                    if (objective != null) {
                        scoreboard.resetSinglePlayerScore(ScoreHolder.forNameOnly(ownerName), objective);
                    }
                }
                case OP_TEAM_ADD -> {
                    final String teamName = dis.readUTF();
                    if (scoreboard.getPlayerTeam(teamName) == null) {
                        scoreboard.addPlayerTeam(teamName);
                    }
                }
                case OP_TEAM_REMOVE -> {
                    final String teamName = dis.readUTF();
                    final PlayerTeam team = scoreboard.getPlayerTeam(teamName);
                    if (team != null) {
                        scoreboard.removePlayerTeam(team);
                    }
                }
                case OP_TEAM_MEMBER_ADD -> {
                    final String teamName = dis.readUTF();
                    final String playerName = dis.readUTF();
                    PlayerTeam team = scoreboard.getPlayerTeam(teamName);
                    if (team == null) {
                        team = scoreboard.addPlayerTeam(teamName);
                    }
                    scoreboard.addPlayerToTeam(playerName, team);
                }
                case OP_TEAM_MEMBER_REMOVE -> {
                    final String teamName = dis.readUTF();
                    final String playerName = dis.readUTF();
                    final PlayerTeam team = scoreboard.getPlayerTeam(teamName);
                    if (team != null) {
                        scoreboard.removePlayerFromTeam(playerName, team);
                    }
                }
                default -> LOGGER.warn("[GoldLeaf-Shard S-004] Unknown scoreboard sync opcode: {}", op);
            }
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Failed to apply inbound scoreboard delta", ex);
        } finally {
            APPLYING_INBOUND.remove();
        }
    }

    static byte[] encodeScoreSet(final String ownerName, final String objectiveName, final int value) {
        try {
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(32);
            try (DataOutputStream dos = new DataOutputStream(baos)) {
                dos.writeByte(OP_SCORE_SET);
                dos.writeUTF(ownerName);
                dos.writeUTF(objectiveName);
                dos.writeInt(value);
            }
            return baos.toByteArray();
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Failed to encode score set", ex);
            return new byte[0];
        }
    }

    static byte[] encodeScoreRemove(final String ownerName, final String objectiveName) {
        try {
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(32);
            try (DataOutputStream dos = new DataOutputStream(baos)) {
                dos.writeByte(OP_SCORE_REMOVE);
                dos.writeUTF(ownerName);
                dos.writeUTF(objectiveName);
            }
            return baos.toByteArray();
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Failed to encode score remove", ex);
            return new byte[0];
        }
    }

    static byte[] encodeTeamOp(final byte op, final String teamName, final String playerName) {
        try {
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(32);
            try (DataOutputStream dos = new DataOutputStream(baos)) {
                dos.writeByte(op);
                dos.writeUTF(teamName);
                if (op == OP_TEAM_MEMBER_ADD || op == OP_TEAM_MEMBER_REMOVE) {
                    dos.writeUTF(playerName);
                }
            }
            return baos.toByteArray();
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Failed to encode team op {}", op, ex);
            return new byte[0];
        }
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        ServerScoreboard.setShardSyncHook(null);
        this.subscriptionHandle.close();
    }
}
