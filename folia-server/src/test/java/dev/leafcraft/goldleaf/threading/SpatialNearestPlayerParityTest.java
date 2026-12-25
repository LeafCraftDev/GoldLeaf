package dev.leafcraft.goldleaf.threading;

import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import net.minecraft.server.level.ServerEntityGetter;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit tests for {@code goldleaf-ADR-061} spatial {@link NearbyPlayers} range-map selection
 * and {@link TargetingConditions#paper$getRange()} accessor ({@code REQ-GL-SCHED-008}).
 *
 * @governedBy goldleaf-ADR-061
 * @trace REQ-GL-SCHED-008, F-001, S-001
 */
class SpatialNearestPlayerParityTest {

    @Test
    void targetingConditionsExposesExactConfiguredRange() {
        final TargetingConditions unlimited = TargetingConditions.forNonCombat();
        assertEquals(-1.0D, unlimited.paper$getRange());

        final TargetingConditions tempt = TargetingConditions.forNonCombat().range(10.0D).ignoreLineOfSight();
        assertEquals(10.0D, tempt.paper$getRange());

        final TargetingConditions copied = tempt.copy();
        assertEquals(10.0D, copied.paper$getRange());
    }

    @Test
    void spatialPlayerMapSelectionPreservesConservativeVanillaBounds() {
        // Non-positive (unlimited) range falls back to getLocalPlayers()
        assertNull(ServerEntityGetter.paper$selectSpatialPlayerMap(-1.0D));
        assertNull(ServerEntityGetter.paper$selectSpatialPlayerMap(0.0D));

        // TemptGoal (10.0), LookAtPlayerGoal (8.0), short-range goals (<= 24.0) use GENERAL_REALLY_SMALL (3-chunk / 48b radius)
        assertEquals(
            NearbyPlayers.NearbyMapType.GENERAL_REALLY_SMALL,
            ServerEntityGetter.paper$selectSpatialPlayerMap(8.0D)
        );
        assertEquals(
            NearbyPlayers.NearbyMapType.GENERAL_REALLY_SMALL,
            ServerEntityGetter.paper$selectSpatialPlayerMap(10.0D)
        );
        assertEquals(
            NearbyPlayers.NearbyMapType.GENERAL_REALLY_SMALL,
            ServerEntityGetter.paper$selectSpatialPlayerMap(ServerEntityGetter.PAPER_SPATIAL_REALLY_SMALL_MAX_RANGE)
        );

        // Zombie (35-40), Blaze (48), Ghast (100), up to 128.0 use GENERAL_SMALL (10-chunk / 160b radius)
        assertEquals(
            NearbyPlayers.NearbyMapType.GENERAL_SMALL,
            ServerEntityGetter.paper$selectSpatialPlayerMap(24.01D)
        );
        assertEquals(
            NearbyPlayers.NearbyMapType.GENERAL_SMALL,
            ServerEntityGetter.paper$selectSpatialPlayerMap(40.0D)
        );
        assertEquals(
            NearbyPlayers.NearbyMapType.GENERAL_SMALL,
            ServerEntityGetter.paper$selectSpatialPlayerMap(ServerEntityGetter.PAPER_SPATIAL_SMALL_MAX_RANGE)
        );

        // Ranges > 128.0 fall back cleanly to linear getLocalPlayers()
        assertNull(ServerEntityGetter.paper$selectSpatialPlayerMap(128.01D));
        assertNull(ServerEntityGetter.paper$selectSpatialPlayerMap(512.0D));
    }
}
