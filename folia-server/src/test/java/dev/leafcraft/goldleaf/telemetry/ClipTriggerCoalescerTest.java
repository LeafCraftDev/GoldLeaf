package dev.leafcraft.goldleaf.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 tests for {@link ClipTriggerCoalescer} ({@code goldleaf-ADR-056} {@code KTELEM-06},
 * {@code REQ-GL-OPS-010}).
 */
final class ClipTriggerCoalescerTest {

    @Test
    void coalescesOverlappingActorTriggersEnforcesRateLimitAndConcurrentCap() {
        final ClipTriggerCoalescer coalescer = new ClipTriggerCoalescer(3, 2, 51);
        final UUID alice = UUID.randomUUID();
        final UUID bob = UUID.randomUUID();
        final UUID charlie = UUID.randomUUID();
        final UUID dave = UUID.randomUUID();

        // 1. Out-of-bounds fails closed (S-004).
        final var bad =
            coalescer.submit(
                new KinematicTelemetryService.ClipTriggerRequest(
                    "anticheat", "grim", alice, List.of(), 200, 15, 15, "lossless-forensic", "oob"),
                1_000L);
        assertEquals(KinematicTelemetryService.ClipTriggerStatus.REJECTED_INVALID_BOUNDS, bad.status());
        assertNull(bad.clipId());

        // 2. First trigger starts a clip; overlapping trigger on same actor coalesces with preserved tags.
        final var first =
            coalescer.submit(
                new KinematicTelemetryService.ClipTriggerRequest(
                    "anticheat", "grim", alice, List.of(bob), 32, 15, 15, "lossless-forensic", "reach-vl"),
                1_000L);
        assertEquals(KinematicTelemetryService.ClipTriggerStatus.STARTED, first.status());
        assertNotNull(first.clipId());
        assertEquals(1, first.coalescedTriggerCount());

        final var second =
            coalescer.submit(
                new KinematicTelemetryService.ClipTriggerRequest(
                    "sleuth", "leafsleuth", bob, List.of(), 32, 10, 20, "lossless-forensic", "sprt-alert"),
                5_000L);
        assertEquals(KinematicTelemetryService.ClipTriggerStatus.COALESCED, second.status());
        assertEquals(first.clipId(), second.clipId());
        assertEquals(2, second.coalescedTriggerCount());
        assertEquals(List.of("reach-vl", "sprt-alert"), coalescer.annotationTagsFor(first.clipId()));

        // 3. Second distinct clip fills global concurrent cap (2); third distinct clip rejected.
        final var third =
            coalescer.submit(
                new KinematicTelemetryService.ClipTriggerRequest(
                    "pvp", "arena", charlie, List.of(), 16, 5, 10, "quantized-replay", "duel-1"),
                5_000L);
        assertEquals(KinematicTelemetryService.ClipTriggerStatus.STARTED, third.status());
        assertEquals(2, coalescer.activeClipCount(5_000L));

        final var capped =
            coalescer.submit(
                new KinematicTelemetryService.ClipTriggerRequest(
                    "pvp", "arena", dave, List.of(), 16, 5, 10, "quantized-replay", "duel-2"),
                5_000L);
        assertEquals(KinematicTelemetryService.ClipTriggerStatus.REJECTED_CONCURRENT_CAP, capped.status());

        // 4. Per-consumer rate limit (3/min) rejects 4th trigger from same consumer within 60s.
        coalescer.submit(
            new KinematicTelemetryService.ClipTriggerRequest(
                "pvp", "arena", charlie, List.of(), 16, 5, 5, "quantized-replay", "mark-2"),
            6_000L);
        final var rateLimited =
            coalescer.submit(
                new KinematicTelemetryService.ClipTriggerRequest(
                    "pvp", "arena", charlie, List.of(), 16, 5, 5, "quantized-replay", "mark-3"),
                7_000L);
        assertEquals(KinematicTelemetryService.ClipTriggerStatus.REJECTED_RATE_LIMITED, rateLimited.status());
    }
}
