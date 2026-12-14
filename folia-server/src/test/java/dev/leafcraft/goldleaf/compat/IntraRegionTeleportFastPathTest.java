package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.leafcraft.goldleaf.compat.IntraRegionTeleportEvaluator.Decision;
import dev.leafcraft.goldleaf.compat.IntraRegionTeleportEvaluator.TeleportPreconditions;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Gate 1A tests for intra-region synchronous {@code CraftEntity#teleport0} /
 * {@code CraftPlayer#teleport0} fast-path precondition &amp; post-event re-validation
 * ({@code goldleaf-ADR-044} §3.3.4, §12 Gate 1A, {@code COMPAT-03}).
 */
final class IntraRegionTeleportFastPathTest {

    @AfterEach
    void tearDown() {
        RegionShardFence.resetDefault();
    }

    @Test
    void allowsSyncFastPathOnlyWhenAllPreconditionsAndPostEventRevalidationHold() {
        final TeleportPreconditions valid = new TeleportPreconditions(true, true, true, true, false, false, false);
        assertEquals(Decision.EXECUTE_SYNC_FAST_PATH, IntraRegionTeleportEvaluator.evaluate(valid));

        // Reject cross-region, unloaded destination, remote lease, invalid/pending entity, or strict mode.
        assertEquals(
            Decision.REJECT_DIFFERENT_REGION_OR_WORLD,
            IntraRegionTeleportEvaluator.evaluate(new TeleportPreconditions(true, false, true, true, false, false, false))
        );
        assertEquals(
            Decision.REJECT_DESTINATION_UNLOADED,
            IntraRegionTeleportEvaluator.evaluate(new TeleportPreconditions(true, true, false, true, false, false, false))
        );
        assertEquals(
            Decision.REJECT_REMOTE_SHARD_LEASE,
            IntraRegionTeleportEvaluator.evaluate(new TeleportPreconditions(true, true, true, true, false, true, false))
        );
        assertEquals(
            Decision.REJECT_ENTITY_INVALID_OR_PENDING,
            IntraRegionTeleportEvaluator.evaluate(new TeleportPreconditions(true, true, true, true, true, false, false))
        );
        assertEquals(
            Decision.DELEGATE_ASYNC_OR_REJECT_STRICT,
            IntraRegionTeleportEvaluator.evaluate(new TeleportPreconditions(true, true, true, true, false, false, true))
        );

        // Post-TeleportEvent listener redirects event.getTo() to another region -> revalidation rejects sync fast path!
        assertEquals(
            Decision.REJECT_DIFFERENT_REGION_OR_WORLD,
            IntraRegionTeleportEvaluator.revalidatePostEvent(
                false,
                new TeleportPreconditions(true, false, true, true, false, false, false)
            )
        );
        assertEquals(
            Decision.REJECT_ENTITY_INVALID_OR_PENDING,
            IntraRegionTeleportEvaluator.revalidatePostEvent(true, valid)
        );
    }

    @Test
    void respectsActiveRegionShardFenceDuringEvaluation() {
        RegionShardFence.register(new RegionShardFence() {
            @Override
            public boolean isMergeFenced(
                final net.minecraft.server.level.ServerLevel world,
                final int sx,
                final int sz,
                final int nx,
                final int nz
            ) {
                return true;
            }

            @Override
            public boolean isRemoteLeasedSection(
                final net.minecraft.server.level.ServerLevel world,
                final int sx,
                final int sz
            ) {
                return sx == 3 && sz == 3;
            }
        });

        final TeleportPreconditions remoteDest =
            TeleportPreconditions.evaluateWithFence(true, true, true, true, false, 3 << 4, 3 << 4);
        assertEquals(Decision.REJECT_REMOTE_SHARD_LEASE, IntraRegionTeleportEvaluator.evaluate(remoteDest));

        final TeleportPreconditions localDest =
            TeleportPreconditions.evaluateWithFence(true, true, true, true, false, 0, 0);
        assertEquals(Decision.EXECUTE_SYNC_FAST_PATH, IntraRegionTeleportEvaluator.evaluate(localDest));
    }
}
