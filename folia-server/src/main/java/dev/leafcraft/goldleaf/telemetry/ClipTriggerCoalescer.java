package dev.leafcraft.goldleaf.telemetry;

import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Consumer-agnostic clip trigger coalescer and rate limiter ({@code goldleaf-ADR-056}
 * {@code KTELEM-06}, {@code REQ-GL-OPS-010}).
 *
 * <p>Validates bounds fail-closed ({@code S-004}), enforces per-consumer triggers-per-minute
 * token buckets and the global concurrent active clip cap, and coalesces overlapping triggers
 * targeting the same actor into one shared multi-actor recording window.</p>
 *
 * @governedBy goldleaf-ADR-056
 * @governedBy goldleaf-ADR-057
 * @governedBy ADR-115
 * @trace REQ-GL-OPS-010
 * @trace S-004
 */
public final class ClipTriggerCoalescer {

    public static final int MAX_PRE_SECONDS = 120;
    public static final int MAX_POST_SECONDS = 120;
    public static final int MAX_SPATIAL_RADIUS_BLOCKS = 128;

    private final int triggersPerMinutePerConsumer;
    private final int maxConcurrentActiveClips;
    private final int maxRingWindowSeconds;

    private final ConcurrentHashMap<String, ConsumerBucket> buckets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ActiveClipWindow> activeClips = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, UUID> actorToActiveClip = new ConcurrentHashMap<>();

    public ClipTriggerCoalescer(
        final int triggersPerMinutePerConsumer,
        final int maxConcurrentActiveClips,
        final int maxRingWindowSeconds
    ) {
        if (triggersPerMinutePerConsumer < 1 || maxConcurrentActiveClips < 1 || maxRingWindowSeconds < 0) {
            throw new IllegalArgumentException("Invalid ClipTriggerCoalescer bounds");
        }
        this.triggersPerMinutePerConsumer = triggersPerMinutePerConsumer;
        this.maxConcurrentActiveClips = maxConcurrentActiveClips;
        this.maxRingWindowSeconds = maxRingWindowSeconds;
    }

    /**
     * Submits a clip trigger request at wall-clock {@code nowMs}.
     */
    public synchronized KinematicTelemetryService.ClipTriggerResult submit(
        final KinematicTelemetryService.ClipTriggerRequest request,
        final long nowMs
    ) {
        Objects.requireNonNull(request, "request");
        expireFinishedWindows(nowMs);

        if (request.preSeconds() < 0
            || request.preSeconds() > MAX_PRE_SECONDS
            || request.postSeconds() < 0
            || request.postSeconds() > MAX_POST_SECONDS
            || request.spatialRadiusBlocks() < 0
            || request.spatialRadiusBlocks() > MAX_SPATIAL_RADIUS_BLOCKS) {
            return new KinematicTelemetryService.ClipTriggerResult(
                KinematicTelemetryService.ClipTriggerStatus.REJECTED_INVALID_BOUNDS,
                null,
                0,
                "Clip trigger bounds out of range"
            );
        }

        final ConsumerBucket bucket =
            this.buckets.computeIfAbsent(request.sourceConsumerId(), ignored -> new ConsumerBucket(nowMs));
        if (!bucket.tryConsume(nowMs, this.triggersPerMinutePerConsumer)) {
            return new KinematicTelemetryService.ClipTriggerResult(
                KinematicTelemetryService.ClipTriggerStatus.REJECTED_RATE_LIMITED,
                null,
                0,
                "Consumer clip trigger rate limit exceeded"
            );
        }

        final int effectivePre = Math.min(request.preSeconds(), this.maxRingWindowSeconds);
        final long windowEndMs = nowMs + request.postSeconds() * 1000L;

        // Check if anchor or any extra actor already belongs to an active recording window.
        UUID existingClipId = this.actorToActiveClip.get(request.anchorActorUuid());
        if (existingClipId == null) {
            for (final UUID extra : request.optionalExtraActors()) {
                existingClipId = this.actorToActiveClip.get(extra);
                if (existingClipId != null) {
                    break;
                }
            }
        }

        if (existingClipId != null) {
            final ActiveClipWindow existing = this.activeClips.get(existingClipId);
            if (existing != null && existing.endWallMs >= nowMs) {
                existing.endWallMs = Math.max(existing.endWallMs, windowEndMs);
                existing.actors.add(request.anchorActorUuid());
                existing.actors.addAll(request.optionalExtraActors());
                existing.annotationTags.add(request.annotationTag());
                final int count = existing.triggerCount.incrementAndGet();
                for (final UUID actor : existing.actors) {
                    this.actorToActiveClip.put(actor, existingClipId);
                }
                return new KinematicTelemetryService.ClipTriggerResult(
                    KinematicTelemetryService.ClipTriggerStatus.COALESCED,
                    existingClipId,
                    count,
                    "Coalesced into active clip (pre=" + effectivePre + "s)"
                );
            }
        }

        if (this.activeClips.size() >= this.maxConcurrentActiveClips) {
            return new KinematicTelemetryService.ClipTriggerResult(
                KinematicTelemetryService.ClipTriggerStatus.REJECTED_CONCURRENT_CAP,
                null,
                0,
                "Global max-concurrent-active-clips cap reached"
            );
        }

        final UUID newClipId = UUID.randomUUID();
        final ActiveClipWindow window = new ActiveClipWindow(newClipId, nowMs, windowEndMs);
        window.actors.add(request.anchorActorUuid());
        window.actors.addAll(request.optionalExtraActors());
        window.annotationTags.add(request.annotationTag());
        this.activeClips.put(newClipId, window);
        for (final UUID actor : window.actors) {
            this.actorToActiveClip.put(actor, newClipId);
        }
        return new KinematicTelemetryService.ClipTriggerResult(
            KinematicTelemetryService.ClipTriggerStatus.STARTED,
            newClipId,
            1,
            "Started clip recording (pre=" + effectivePre + "s)"
        );
    }

    public synchronized int activeClipCount(final long nowMs) {
        expireFinishedWindows(nowMs);
        return this.activeClips.size();
    }

    public synchronized List<String> annotationTagsFor(final UUID clipId) {
        final ActiveClipWindow window = this.activeClips.get(clipId);
        return window == null ? List.of() : List.copyOf(window.annotationTags);
    }

    public synchronized void clear() {
        this.activeClips.clear();
        this.actorToActiveClip.clear();
        this.buckets.clear();
    }

    private void expireFinishedWindows(final long nowMs) {
        final List<UUID> expired = new ArrayList<>();
        for (final var entry : this.activeClips.entrySet()) {
            if (entry.getValue().endWallMs < nowMs) {
                expired.add(entry.getKey());
            }
        }
        for (final UUID clipId : expired) {
            final ActiveClipWindow removed = this.activeClips.remove(clipId);
            if (removed != null) {
                for (final UUID actor : removed.actors) {
                    this.actorToActiveClip.remove(actor, clipId);
                }
            }
        }
    }

    private static final class ConsumerBucket {
        private long windowStartMs;
        private int count;

        ConsumerBucket(final long nowMs) {
            this.windowStartMs = nowMs;
        }

        boolean tryConsume(final long nowMs, final int limitPerMinute) {
            if (nowMs - this.windowStartMs >= 60_000L) {
                this.windowStartMs = nowMs;
                this.count = 0;
            }
            if (this.count >= limitPerMinute) {
                return false;
            }
            this.count++;
            return true;
        }
    }

    private static final class ActiveClipWindow {
        final UUID clipId;
        final long startWallMs;
        long endWallMs;
        final Set<UUID> actors = new HashSet<>();
        final List<String> annotationTags = new ArrayList<>();
        final AtomicInteger triggerCount = new AtomicInteger(1);

        ActiveClipWindow(final UUID clipId, final long startWallMs, final long endWallMs) {
            this.clipId = clipId;
            this.startWallMs = startWallMs;
            this.endWallMs = endWallMs;
        }
    }
}
