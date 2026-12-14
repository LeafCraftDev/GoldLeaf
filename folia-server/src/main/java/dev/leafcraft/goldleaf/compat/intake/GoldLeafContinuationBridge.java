package dev.leafcraft.goldleaf.compat.intake;

import io.papermc.paper.spi.PaperCompatLocalitySpi;
import java.util.Objects;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Entity;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runtime trampoline invoked by bytecode lifted via {@link BoundedTailContinuationLifter}
 * ({@code goldleaf-ADR-044} §5.3, {@code COMPAT-05}, {@code S-004}, {@code S-005}).
 *
 * <p>Executes inline ({@code ~0 ns} overhead) when the calling thread already owns both the target
 * entity and destination chunk region; otherwise dispatches {@link Entity#teleportAsync} and
 * executes {@code tailContinuation} on the entity's post-teleport owning region thread without
 * blocking any tick thread.</p>
 */
public final class GoldLeafContinuationBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafContinuationBridge.class);

    private GoldLeafContinuationBridge() {
    }

    public static void teleportThenRun(
        final Entity entity,
        final Location destination,
        final Runnable tailContinuation
    ) {
        teleportThenRun(entity, destination, PlayerTeleportEvent.TeleportCause.PLUGIN, tailContinuation);
    }

    public static void teleportThenRun(
        final Entity entity,
        final Location destination,
        final PlayerTeleportEvent.TeleportCause cause,
        final Runnable tailContinuation
    ) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(destination, "destination");
        Objects.requireNonNull(tailContinuation, "tailContinuation");
        final PlayerTeleportEvent.TeleportCause effectiveCause =
            cause != null ? cause : PlayerTeleportEvent.TeleportCause.PLUGIN;

        if (!PaperCompatLocalitySpi.isEngineManagedLocalityActive()) {
            entity.teleport(destination, effectiveCause);
            tailContinuation.run();
            return;
        }

        if (canExecuteInline(entity, destination)) {
            if (entity.teleport(destination, effectiveCause)) {
                tailContinuation.run();
            }
            return;
        }

        PaperCompatLocalitySpi.recordImplicitMutationAudit("Entity#teleportTailLift");
        entity.teleportAsync(destination, effectiveCause).whenComplete((success, error) -> {
            if (error != null) {
                LOGGER.warn("Async teleport tail continuation aborted due to teleport failure", error);
                return;
            }
            if (!Boolean.TRUE.equals(success)) {
                return;
            }
            runOnEntityOwner(entity, tailContinuation);
        });
    }

    private static boolean canExecuteInline(final Entity entity, final Location destination) {
        if (destination.getWorld() == null || !entity.isValid()) {
            return false;
        }
        try {
            return Bukkit.isOwnedByCurrentRegion(entity)
                && Bukkit.isOwnedByCurrentRegion(destination)
                && destination.getWorld().isChunkLoaded(destination.getBlockX() >> 4, destination.getBlockZ() >> 4);
        } catch (final RuntimeException ignored) {
            return false;
        }
    }

    private static void runOnEntityOwner(final Entity entity, final Runnable tailContinuation) {
        try {
            if (Bukkit.isOwnedByCurrentRegion(entity)) {
                tailContinuation.run();
                return;
            }
        } catch (final RuntimeException ignored) {
            // Fall through to CraftEntity immediate scheduler if Bukkit server isn't live (unit tests).
        }
        if (entity instanceof CraftEntity craftEntity) {
            craftEntity.taskScheduler.scheduleImmediate(nmsEntity -> tailContinuation.run(), null);
            return;
        }
        tailContinuation.run();
    }
}
