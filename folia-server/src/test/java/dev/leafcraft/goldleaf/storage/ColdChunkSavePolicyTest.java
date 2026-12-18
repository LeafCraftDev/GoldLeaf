package dev.leafcraft.goldleaf.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit and boundary verification for {@link ColdChunkSavePolicy} covering ProtoChunk/LevelChunk
 * skip rules, exact {@code minInhabitedTicks} and {@code minRevisits} boundaries, revisit sketch
 * saturation ({@code MAX_REVISIT_COUNT = 255}), null {@code worldId} fallback, telemetry reset,
 * summary formatting, and balanced {@code NATURAL_TICK_DEPTH} tracking ({@code goldleaf-ADR-005},
 * {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * @governedBy goldleaf-ADR-005
 * @trace S-002, S-004, S-005
 */
final class ColdChunkSavePolicyTest {

    private ColdChunkSavePolicy policy;

    @BeforeEach
    void setUp() {
        this.policy = new ColdChunkSavePolicy();
        ColdChunkSavePolicy.resetNaturalTickDepth();
    }

    @AfterEach
    void tearDown() {
        ColdChunkSavePolicy.resetNaturalTickDepth();
    }

    @Test
    void disabledPolicyNeverSkipsAndProtoChunkRulesHandleFreshModifiedAndPdcDirty() {
        assertSame(ColdChunkSavePolicy.global(), ColdChunkSavePolicy.global());
        assertNotNull(ColdChunkSavePolicy.global());

        // Disabled -> never skips either ProtoChunk or LevelChunk, increments zero counters
        assertFalse(this.policy.shouldSkipSave("overworld", false, true, false, false, 0L, 1L, false, 100L, 2));
        assertFalse(this.policy.shouldSkipSave("overworld", true, true, false, false, 0L, 1L, false, 100L, 2));
        assertEquals(0L, this.policy.skippedProtoChunkSaves());
        assertEquals(0L, this.policy.skippedLevelChunkSaves());

        // ProtoChunk (!isLevelChunk): non-fresh, postGenModified, or pdcDirty must NOT skip
        assertFalse(this.policy.shouldSkipSave("overworld", false, false, false, false, 0L, 2L, true, 100L, 2));
        assertFalse(this.policy.shouldSkipSave("overworld", false, true, true, false, 0L, 3L, true, 100L, 2));
        assertFalse(this.policy.shouldSkipSave("overworld", false, true, false, true, 0L, 4L, true, 100L, 2));
        assertEquals(0L, this.policy.skippedProtoChunkSaves());

        // Fresh, untouched ProtoChunk skips and increments skippedProtoChunkSaves
        assertTrue(this.policy.shouldSkipSave("overworld", false, true, false, false, 0L, 5L, true, 100L, 2));
        assertEquals(1L, this.policy.skippedProtoChunkSaves());
        assertEquals(0L, this.policy.skippedLevelChunkSaves());
    }

    @Test
    void levelChunkSkipRulesEnforceFreshModifiedWarmAndRevisitExactBoundaries() {
        // Disk-loaded (!generatedFresh) LevelChunk is never skipped and does not bump persistedModified
        assertFalse(this.policy.shouldSkipSave("overworld", true, false, false, false, 0L, 10L, true, 100L, 2));
        assertEquals(0L, this.policy.persistedModified());

        // postGenModified or pdcDirty forces persistence and increments persistedModified
        assertFalse(this.policy.shouldSkipSave("overworld", true, true, true, false, 0L, 11L, true, 100L, 2));
        assertFalse(this.policy.shouldSkipSave("overworld", true, true, false, true, 0L, 12L, true, 100L, 2));
        assertEquals(2L, this.policy.persistedModified());

        // minInhabitedTicks exact boundary: inhabitedTime == minInhabitedTicks persists; minInhabitedTicks - 1 skips
        assertFalse(this.policy.shouldSkipSave("overworld", true, true, false, false, 100L, 13L, true, 100L, 2));
        assertEquals(1L, this.policy.persistedWarm());
        assertTrue(this.policy.shouldSkipSave("overworld", true, true, false, false, 99L, 14L, true, 100L, 2));
        assertEquals(1L, this.policy.skippedLevelChunkSaves());

        // minInhabitedTicks == 0 persists at inhabitedTime == 0; negative minInhabitedTicks disables warm gate
        assertFalse(this.policy.shouldSkipSave("overworld", true, true, false, false, 0L, 15L, true, 0L, 2));
        assertEquals(2L, this.policy.persistedWarm());
        assertTrue(this.policy.shouldSkipSave("overworld", true, true, false, false, 999L, 16L, true, -1L, 0));
        assertEquals(2L, this.policy.skippedLevelChunkSaves());

        // minRevisits exact boundary: revisitCount == 1 (< 2) skips; revisitCount == 2 (>= 2) persists
        final long revisitKey = 0x1234_5678_9ABCL;
        assertEquals(0, this.policy.revisitCount("overworld", revisitKey));
        assertEquals(1, this.policy.recordFreshGeneration("overworld", revisitKey));
        assertEquals(1, this.policy.revisitCount("overworld", revisitKey));
        assertTrue(this.policy.shouldSkipSave("overworld", true, true, false, false, 0L, revisitKey, true, 100L, 2));
        assertEquals(3L, this.policy.skippedLevelChunkSaves());

        assertEquals(2, this.policy.recordFreshGeneration("overworld", revisitKey));
        assertFalse(this.policy.shouldSkipSave("overworld", true, true, false, false, 0L, revisitKey, true, 100L, 2));
        assertEquals(1L, this.policy.persistedRevisited());

        // minRevisits <= 0 disables revisit check even when revisitCount > 0
        assertTrue(this.policy.shouldSkipSave("overworld", true, true, false, false, 0L, revisitKey, true, 100L, 0));
        assertEquals(4L, this.policy.skippedLevelChunkSaves());
    }

    @Test
    void revisitCounterSaturatesAt255SupportsNullWorldResetTelemetryAndFormatSummary() {
        final long chunkKey = 42L;
        assertEquals(0, this.policy.revisitCount(null, chunkKey));
        int last = 0;
        for (int i = 0; i < 300; i++) {
            last = this.policy.recordFreshGeneration(null, chunkKey);
        }
        assertEquals(255, last, "Revisit counter must saturate cleanly at MAX_REVISIT_COUNT = 255");
        assertEquals(255, this.policy.revisitCount(null, chunkKey));
        assertEquals(255, this.policy.revisitCount("default", chunkKey), "Null worldId must map to \"default\"");

        // Trigger every telemetry counter and verify formatSummary()
        this.policy.shouldSkipSave(null, true, true, false, false, 0L, 1001L, true, 100L, 2);
        this.policy.shouldSkipSave(null, false, true, false, false, 0L, 1002L, true, 100L, 2);
        this.policy.shouldSkipSave(null, true, true, true, false, 0L, 1003L, true, 100L, 2);
        this.policy.shouldSkipSave(null, true, true, false, false, 100L, 1004L, true, 100L, 2);
        this.policy.shouldSkipSave(null, true, true, false, false, 0L, chunkKey, true, 100L, 2);

        final String summary = this.policy.formatSummary();
        assertTrue(summary.contains("skippedLevel=1"), summary);
        assertTrue(summary.contains("skippedProto=1"), summary);
        assertTrue(summary.contains("persistedModified=1"), summary);
        assertTrue(summary.contains("persistedWarm=1"), summary);
        assertTrue(summary.contains("persistedRevisited=1"), summary);

        // resetTelemetry clears all counters AND revisit sketches
        this.policy.resetTelemetry();
        assertEquals(0L, this.policy.skippedLevelChunkSaves());
        assertEquals(0L, this.policy.skippedProtoChunkSaves());
        assertEquals(0L, this.policy.persistedModified());
        assertEquals(0L, this.policy.persistedWarm());
        assertEquals(0L, this.policy.persistedRevisited());
        assertEquals(0, this.policy.revisitCount(null, chunkKey));
    }

    @Test
    void naturalTickDepthBalancesNestedEnterExitAndGuardsUnderflowAtZero() {
        // Underflow guard: extra exits at depth 0 never wrap negative
        ColdChunkSavePolicy.exitNaturalTick();
        ColdChunkSavePolicy.exitNaturalTick();
        assertFalse(this.policy.shouldIgnoreNaturalTickModification());

        // Balanced nested enter/exit + resetNaturalTickDepth cleanup
        ColdChunkSavePolicy.enterNaturalTick();
        ColdChunkSavePolicy.enterNaturalTick();
        ColdChunkSavePolicy.exitNaturalTick();
        ColdChunkSavePolicy.exitNaturalTick();
        ColdChunkSavePolicy.exitNaturalTick();
        ColdChunkSavePolicy.resetNaturalTickDepth();
        assertFalse(this.policy.shouldIgnoreNaturalTickModification());

        // Default GoldLeafConfig (cold save disabled) returns false cleanly on config-driven overload
        assertFalse(this.policy.shouldSkipSave("overworld", true, true, false, false, 0L, 999L));
    }
}
