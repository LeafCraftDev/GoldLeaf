package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.common.util.TickThread;
import dev.leafcraft.goldleaf.audit.GoldLeafAuditService;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.pitr.LcpArchiveEngine;
import io.github.dailystruggle.anvil.recovery.CrossPlaneRecoveryEngine;
import io.github.dailystruggle.anvil.substrate.RecoveryProvenance;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opt-in off-tick Tier 5 combinatorial cross-plane recovery coordinator
 * ({@code goldleaf-ADR-058}, {@code SUBSTRATE-ICD-1.0}, {@code SUB-03}, {@code SUB-04},
 * {@code S-004}, {@code S-005}).
 *
 * <p>Reconstructs multi-bit-corrupted live {@code .lca} chunk sections strictly on off-tick I/O
 * workers by combining intact {@link GoldLeafPitrService} anchors with atomic
 * {@link GoldLeafAuditService} {@code Disk U RAM} events. Authoritative disk persistence is gated
 * strictly on {@link RecoveryProvenance#EXACT_HASH_VERIFIED} or
 * {@link RecoveryProvenance#EXACT_REPLAY}; degraded {@link RecoveryProvenance#BOUNDED_STALE_ANCHOR}
 * reads never overwrite disk and require explicit {@code allow-bounded-stale-fallback: true}.</p>
 *
 * @governedBy goldleaf-ADR-058, anvil-api-ADR-009, ADR-115
 * @trace REQ-GL-STOR-010, REQ-GL-STOR-011, S-004, S-005
 */
public final class GoldLeafCrossPlaneRecoveryService {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafCrossPlaneRecoveryService.class);
    private static final long RATE_WINDOW_MILLIS = 60_000L;

    private static final GoldLeafCrossPlaneRecoveryService GLOBAL =
        new GoldLeafCrossPlaneRecoveryService(
            GoldLeafPitrService::global,
            GoldLeafAuditService::global,
            TickThread::isTickThread,
            System::currentTimeMillis
        );

    private record SectionKey(String worldId, int chunkX, int chunkZ, int sectionY) {}

    /** Atomic disk persistence callback for a single exact-provenance healed section. */
    @FunctionalInterface
    public interface SectionPersister {
        void persist(int[] sectionVoxelsYzx) throws IOException;
    }

    /** Atomic disk persistence callback for an exact-provenance healed chunk. */
    @FunctionalInterface
    public interface ChunkPersister {
        void persist(int[][] sectionsYzx) throws IOException;
    }

    /** Outcome of a single off-tick Tier 5 {@code .lca} section recovery attempt. */
    public record LiveSectionRecoveryOutcome(
        RecoveryProvenance provenance,
        int @Nullable [] sectionVoxelsYzx,
        long anchorEpochId,
        int replayedEvents,
        boolean persistedToDisk,
        boolean readable,
        boolean rateLimited,
        List<String> diagnostics
    ) {
        public LiveSectionRecoveryOutcome {
            Objects.requireNonNull(provenance, "provenance");
            diagnostics = List.copyOf(diagnostics);
        }

        static LiveSectionRecoveryOutcome disabled() {
            return new LiveSectionRecoveryOutcome(
                RecoveryProvenance.UNRECOVERABLE, null, 0L, 0, false, false, false,
                List.of("history.recovery.live-cross-plane-heal is disabled")
            );
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof LiveSectionRecoveryOutcome other)) {
                return false;
            }
            return this.anchorEpochId == other.anchorEpochId
                && this.replayedEvents == other.replayedEvents
                && this.persistedToDisk == other.persistedToDisk
                && this.readable == other.readable
                && this.rateLimited == other.rateLimited
                && this.provenance == other.provenance
                && Arrays.equals(this.sectionVoxelsYzx, other.sectionVoxelsYzx)
                && this.diagnostics.equals(other.diagnostics);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.provenance, this.anchorEpochId, this.replayedEvents,
                this.persistedToDisk, this.readable, this.rateLimited, this.diagnostics
            );
            return 31 * result + Arrays.hashCode(this.sectionVoxelsYzx);
        }

        @Override
        public String toString() {
            return "LiveSectionRecoveryOutcome[provenance=" + this.provenance
                + ", sectionVoxelsYzx=" + Arrays.toString(this.sectionVoxelsYzx)
                + ", anchorEpochId=" + this.anchorEpochId
                + ", replayedEvents=" + this.replayedEvents
                + ", persistedToDisk=" + this.persistedToDisk
                + ", readable=" + this.readable
                + ", rateLimited=" + this.rateLimited
                + ", diagnostics=" + this.diagnostics + "]";
        }
    }

    /** Outcome of an off-tick Tier 5 full-chunk {@code .lca} recovery attempt. */
    public record LiveChunkRecoveryOutcome(
        RecoveryProvenance worstProvenance,
        int @Nullable [][] sectionsYzx,
        long anchorEpochId,
        int totalReplayedEvents,
        boolean persistedToDisk,
        boolean readable,
        boolean rateLimited,
        List<String> diagnostics
    ) {
        public LiveChunkRecoveryOutcome {
            Objects.requireNonNull(worstProvenance, "worstProvenance");
            diagnostics = List.copyOf(diagnostics);
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof LiveChunkRecoveryOutcome other)) {
                return false;
            }
            return this.anchorEpochId == other.anchorEpochId
                && this.totalReplayedEvents == other.totalReplayedEvents
                && this.persistedToDisk == other.persistedToDisk
                && this.readable == other.readable
                && this.rateLimited == other.rateLimited
                && this.worstProvenance == other.worstProvenance
                && Arrays.deepEquals(this.sectionsYzx, other.sectionsYzx)
                && this.diagnostics.equals(other.diagnostics);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.worstProvenance, this.anchorEpochId, this.totalReplayedEvents,
                this.persistedToDisk, this.readable, this.rateLimited, this.diagnostics
            );
            return 31 * result + Arrays.deepHashCode(this.sectionsYzx);
        }

        @Override
        public String toString() {
            return "LiveChunkRecoveryOutcome[worstProvenance=" + this.worstProvenance
                + ", sectionsYzx=" + Arrays.deepToString(this.sectionsYzx)
                + ", anchorEpochId=" + this.anchorEpochId
                + ", totalReplayedEvents=" + this.totalReplayedEvents
                + ", persistedToDisk=" + this.persistedToDisk
                + ", readable=" + this.readable
                + ", rateLimited=" + this.rateLimited
                + ", diagnostics=" + this.diagnostics + "]";
        }
    }

    private final Supplier<@Nullable GoldLeafPitrService> pitrSupplier;
    private final Supplier<@Nullable GoldLeafAuditService> auditSupplier;
    private final BooleanSupplier tickThreadChecker;
    private final LongSupplier clockMillis;
    private final CrossPlaneRecoveryEngine engine = new CrossPlaneRecoveryEngine();
    private final ConcurrentHashMap<SectionKey, Boolean> inFlight = new ConcurrentHashMap<>();
    private final Object rateLock = new Object();
    private final Deque<Long> recentAttemptsMillis = new ArrayDeque<>();

    private final AtomicLong exactRecoveriesTotal = new AtomicLong();
    private final AtomicLong degradedFallbacksTotal = new AtomicLong();
    private final AtomicLong unrecoverableFaultsTotal = new AtomicLong();
    private final AtomicLong rateLimitedDropsTotal = new AtomicLong();
    private final AtomicLong diskPersistsTotal = new AtomicLong();

    private volatile boolean enabled = false;
    private volatile boolean allowBoundedStaleFallback = false;
    private volatile int maxLiveReplaysPerMinute = 60;

    public GoldLeafCrossPlaneRecoveryService(
        final Supplier<@Nullable GoldLeafPitrService> pitrSupplier,
        final Supplier<@Nullable GoldLeafAuditService> auditSupplier,
        final BooleanSupplier tickThreadChecker,
        final LongSupplier clockMillis
    ) {
        this.pitrSupplier = Objects.requireNonNull(pitrSupplier, "pitrSupplier");
        this.auditSupplier = Objects.requireNonNull(auditSupplier, "auditSupplier");
        this.tickThreadChecker = Objects.requireNonNull(tickThreadChecker, "tickThreadChecker");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    }

    public static GoldLeafCrossPlaneRecoveryService global() {
        return GLOBAL;
    }

    /** Applies fail-closed {@code history.recovery.*} configuration values ({@code SUB-03}, {@code SUB-04}). */
    public void configure(final GoldLeafConfig.History.@Nullable Recovery cfg) {
        if (cfg == null) {
            this.enabled = false;
            this.allowBoundedStaleFallback = false;
            this.maxLiveReplaysPerMinute = 60;
            return;
        }
        this.enabled = cfg.liveCrossPlaneHeal;
        this.allowBoundedStaleFallback = cfg.allowBoundedStaleFallback;
        this.maxLiveReplaysPerMinute = Math.max(1, Math.min(6_000, cfg.maxLiveReplaysPerMinute));
    }

    public boolean isEnabled() {
        return this.enabled;
    }

    public boolean isAllowBoundedStaleFallback() {
        return this.allowBoundedStaleFallback;
    }

    public int maxLiveReplaysPerMinute() {
        return this.maxLiveReplaysPerMinute;
    }

    /**
     * Attempts off-tick Tier 5 reconstruction of a single corrupted {@code .lca} section.
     *
     * <p>Rejects tick-thread callers immediately with {@link IllegalStateException} ({@code S-005}).
     * Invokes {@code atomicDiskPersister} strictly when {@code provenance.allowsAutomaticDiskPersistence()}
     * is {@code true} ({@code SUB-04}, {@code S-004}).</p>
     */
    public LiveSectionRecoveryOutcome recoverCorruptLcaSectionOffTick(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final int sectionY,
        final int minSectionY,
        final @Nullable SectionPersister atomicDiskPersister
    ) throws IOException {
        Objects.requireNonNull(worldId, "worldId");
        enforceOffTick();
        if (!this.enabled) {
            return LiveSectionRecoveryOutcome.disabled();
        }
        final SectionKey key = new SectionKey(worldId, chunkX, chunkZ, sectionY);
        if (this.inFlight.putIfAbsent(key, Boolean.TRUE) != null) {
            this.unrecoverableFaultsTotal.incrementAndGet();
            LOGGER.warn(
                "[GoldLeaf-Recovery S-004] Re-entrant Tier 5 recovery blocked for {} ({},{}) secY={}",
                worldId, chunkX, chunkZ, sectionY
            );
            return new LiveSectionRecoveryOutcome(
                RecoveryProvenance.UNRECOVERABLE, null, 0L, 0, false, false, false,
                List.of("Re-entrant live cross-plane recovery blocked")
            );
        }
        try {
            if (!tryAcquireRateToken()) {
                this.rateLimitedDropsTotal.incrementAndGet();
                LOGGER.warn(
                    "[GoldLeaf-Recovery S-004/S-005] Live Tier 5 recovery rate limit ({}/min) exceeded for {} ({},{}) secY={}",
                    this.maxLiveReplaysPerMinute, worldId, chunkX, chunkZ, sectionY
                );
                return new LiveSectionRecoveryOutcome(
                    RecoveryProvenance.UNRECOVERABLE, null, 0L, 0, false, false, true,
                    List.of("Live cross-plane recovery rate limit exceeded")
                );
            }
            final GoldLeafPitrService pitr = this.pitrSupplier.get();
            final LcpArchiveEngine pitrEng = pitr != null && pitr.isActive() ? pitr.engineForAuditLink() : null;
            if (pitrEng == null) {
                this.unrecoverableFaultsTotal.incrementAndGet();
                LOGGER.warn(
                    "[GoldLeaf-Recovery S-004] PITR archive inactive; cannot recover corrupt .lca section {} ({},{}) secY={}",
                    worldId, chunkX, chunkZ, sectionY
                );
                return new LiveSectionRecoveryOutcome(
                    RecoveryProvenance.UNRECOVERABLE, null, 0L, 0, false, false, false,
                    List.of("GoldLeafPitrService is inactive")
                );
            }
            final GoldLeafAuditService audit = this.auditSupplier.get();
            final CrossPlaneRecoveryEngine.SectionRecoveryResult result =
                audit != null && audit.isActive()
                    ? audit.recoverLcaSectionAtomicOffTick(
                        this.engine, pitrEng, worldId, chunkX, chunkZ, sectionY, minSectionY
                    )
                    : this.engine.recoverCorruptLcaSection(
                        worldId, chunkX, chunkZ, sectionY, minSectionY, Long.MIN_VALUE,
                        pitrEng, null, List.of(), false
                    );

            if (result.provenance().allowsAutomaticDiskPersistence() && result.sectionVoxelsYzx() != null) {
                boolean persisted = false;
                if (atomicDiskPersister != null) {
                    try {
                        atomicDiskPersister.persist(result.sectionVoxelsYzx());
                        persisted = true;
                        this.diskPersistsTotal.incrementAndGet();
                    } catch (final IOException writeEx) {
                        LOGGER.warn(
                            "[GoldLeaf-Recovery S-004] Atomic disk persistence failed for {} ({},{}) secY={}",
                            worldId, chunkX, chunkZ, sectionY, writeEx
                        );
                    }
                }
                this.exactRecoveriesTotal.incrementAndGet();
                LOGGER.warn(
                    "[GoldLeaf-Recovery S-004] Tier 5 recovered corrupt .lca section {} ({},{}) secY={} provenance={} anchorEpoch={} replayedEvents={} persisted={}",
                    worldId, chunkX, chunkZ, sectionY,
                    result.provenance(), result.anchorEpochId(), result.replayedEvents(), persisted
                );
                return new LiveSectionRecoveryOutcome(
                    result.provenance(),
                    result.sectionVoxelsYzx(),
                    result.anchorEpochId(),
                    result.replayedEvents(),
                    persisted,
                    true,
                    false,
                    result.diagnostics()
                );
            }

            if (result.provenance() == RecoveryProvenance.BOUNDED_STALE_ANCHOR
                && result.sectionVoxelsYzx() != null) {
                this.degradedFallbacksTotal.incrementAndGet();
                final boolean readable = this.allowBoundedStaleFallback;
                LOGGER.warn(
                    "[GoldLeaf-Recovery S-004] Degraded BOUNDED_STALE_ANCHOR for {} ({},{}) secY={} anchorEpoch={} mismatches={} allowFallback={} (disk overwrite forbidden)",
                    worldId, chunkX, chunkZ, sectionY,
                    result.anchorEpochId(), result.continuityMismatches(), readable
                );
                return new LiveSectionRecoveryOutcome(
                    RecoveryProvenance.BOUNDED_STALE_ANCHOR,
                    readable ? result.sectionVoxelsYzx() : null,
                    result.anchorEpochId(),
                    result.replayedEvents(),
                    false,
                    readable,
                    false,
                    result.diagnostics()
                );
            }

            this.unrecoverableFaultsTotal.incrementAndGet();
            LOGGER.warn(
                "[GoldLeaf-Recovery S-004] Unrecoverable corrupt .lca section {} ({},{}) secY={} diagnostics={}",
                worldId, chunkX, chunkZ, sectionY, result.diagnostics()
            );
            return new LiveSectionRecoveryOutcome(
                RecoveryProvenance.UNRECOVERABLE,
                null,
                result.anchorEpochId(),
                result.replayedEvents(),
                false,
                false,
                false,
                result.diagnostics()
            );
        } finally {
            this.inFlight.remove(key);
        }
    }

    /**
     * Attempts off-tick Tier 5 reconstruction of all {@code sectionCount} sections in a corrupted
     * {@code .lca} chunk. Persists atomically strictly when every section achieves exact provenance
     * ({@code SUB-04}, {@code S-004}, {@code S-005}).
     */
    public LiveChunkRecoveryOutcome recoverCorruptLcaChunkOffTick(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final int minSectionY,
        final int sectionCount,
        final @Nullable ChunkPersister atomicChunkPersister
    ) throws IOException {
        Objects.requireNonNull(worldId, "worldId");
        enforceOffTick();
        if (!this.enabled) {
            return new LiveChunkRecoveryOutcome(
                RecoveryProvenance.UNRECOVERABLE, null, 0L, 0, false, false, false,
                List.of("history.recovery.live-cross-plane-heal is disabled")
            );
        }
        final SectionKey chunkGuard = new SectionKey(worldId, chunkX, chunkZ, Integer.MIN_VALUE);
        if (this.inFlight.putIfAbsent(chunkGuard, Boolean.TRUE) != null) {
            this.unrecoverableFaultsTotal.incrementAndGet();
            return new LiveChunkRecoveryOutcome(
                RecoveryProvenance.UNRECOVERABLE, null, 0L, 0, false, false, false,
                List.of("Re-entrant live cross-plane chunk recovery blocked")
            );
        }
        try {
            if (!tryAcquireRateToken()) {
                this.rateLimitedDropsTotal.incrementAndGet();
                return new LiveChunkRecoveryOutcome(
                    RecoveryProvenance.UNRECOVERABLE, null, 0L, 0, false, false, true,
                    List.of("Live cross-plane recovery rate limit exceeded")
                );
            }
            final GoldLeafPitrService pitr = this.pitrSupplier.get();
            final LcpArchiveEngine pitrEng = pitr != null && pitr.isActive() ? pitr.engineForAuditLink() : null;
            if (pitrEng == null) {
                this.unrecoverableFaultsTotal.incrementAndGet();
                return new LiveChunkRecoveryOutcome(
                    RecoveryProvenance.UNRECOVERABLE, null, 0L, 0, false, false, false,
                    List.of("GoldLeafPitrService is inactive")
                );
            }
            final GoldLeafAuditService audit = this.auditSupplier.get();
            final int[][] sections = new int[sectionCount][];
            final List<String> diagnostics = new ArrayList<>();
            boolean allExact = true;
            boolean anyUnrecoverable = false;
            long anchorEpochId = 0L;
            int totalReplayed = 0;

            for (int s = 0; s < sectionCount; s++) {
                final int secY = minSectionY + s;
                final CrossPlaneRecoveryEngine.SectionRecoveryResult secRes =
                    audit != null && audit.isActive()
                        ? audit.recoverLcaSectionAtomicOffTick(
                            this.engine, pitrEng, worldId, chunkX, chunkZ, secY, minSectionY
                        )
                        : this.engine.recoverCorruptLcaSection(
                            worldId, chunkX, chunkZ, secY, minSectionY, Long.MIN_VALUE,
                            pitrEng, null, List.of(), false
                        );
                if (secRes.anchorEpochId() > 0L) {
                    anchorEpochId = secRes.anchorEpochId();
                }
                totalReplayed += secRes.replayedEvents();
                if (!secRes.provenance().allowsAutomaticDiskPersistence()) {
                    allExact = false;
                }
                if (secRes.provenance() == RecoveryProvenance.UNRECOVERABLE || secRes.sectionVoxelsYzx() == null) {
                    anyUnrecoverable = true;
                    diagnostics.addAll(secRes.diagnostics());
                    break;
                }
                sections[s] = secRes.sectionVoxelsYzx();
            }

            if (anyUnrecoverable) {
                this.unrecoverableFaultsTotal.incrementAndGet();
                LOGGER.warn(
                    "[GoldLeaf-Recovery S-004] Unrecoverable corrupt .lca chunk {} ({},{}) diagnostics={}",
                    worldId, chunkX, chunkZ, diagnostics
                );
                return new LiveChunkRecoveryOutcome(
                    RecoveryProvenance.UNRECOVERABLE, null, anchorEpochId, totalReplayed,
                    false, false, false, diagnostics
                );
            }

            if (allExact) {
                boolean persisted = false;
                if (atomicChunkPersister != null) {
                    try {
                        atomicChunkPersister.persist(sections);
                        persisted = true;
                        this.diskPersistsTotal.incrementAndGet();
                    } catch (final IOException writeEx) {
                        LOGGER.warn(
                            "[GoldLeaf-Recovery S-004] Atomic disk persistence failed for chunk {} ({},{})",
                            worldId, chunkX, chunkZ, writeEx
                        );
                    }
                }
                this.exactRecoveriesTotal.incrementAndGet();
                LOGGER.warn(
                    "[GoldLeaf-Recovery S-004] Tier 5 recovered corrupt .lca chunk {} ({},{}) provenance=EXACT_REPLAY anchorEpoch={} replayedEvents={} persisted={}",
                    worldId, chunkX, chunkZ, anchorEpochId, totalReplayed, persisted
                );
                return new LiveChunkRecoveryOutcome(
                    RecoveryProvenance.EXACT_REPLAY, sections, anchorEpochId, totalReplayed,
                    persisted, true, false, diagnostics
                );
            }

            this.degradedFallbacksTotal.incrementAndGet();
            final boolean readable = this.allowBoundedStaleFallback;
            LOGGER.warn(
                "[GoldLeaf-Recovery S-004] Degraded BOUNDED_STALE_ANCHOR chunk recovery for {} ({},{}) allowFallback={} (disk overwrite forbidden)",
                worldId, chunkX, chunkZ, readable
            );
            return new LiveChunkRecoveryOutcome(
                RecoveryProvenance.BOUNDED_STALE_ANCHOR,
                readable ? sections : null,
                anchorEpochId,
                totalReplayed,
                false,
                readable,
                false,
                diagnostics
            );
        } finally {
            this.inFlight.remove(chunkGuard);
        }
    }

    public long exactRecoveriesTotal() {
        return this.exactRecoveriesTotal.get();
    }

    public long degradedFallbacksTotal() {
        return this.degradedFallbacksTotal.get();
    }

    public long unrecoverableFaultsTotal() {
        return this.unrecoverableFaultsTotal.get();
    }

    public long rateLimitedDropsTotal() {
        return this.rateLimitedDropsTotal.get();
    }

    public long diskPersistsTotal() {
        return this.diskPersistsTotal.get();
    }

    private void enforceOffTick() {
        if (this.tickThreadChecker.getAsBoolean()) {
            throw new IllegalStateException(
                "GoldLeafCrossPlaneRecoveryService must execute strictly on off-tick I/O workers (S-005)"
            );
        }
    }

    private boolean tryAcquireRateToken() {
        final long now = this.clockMillis.getAsLong();
        final long cutoff = now - RATE_WINDOW_MILLIS;
        synchronized (this.rateLock) {
            while (!this.recentAttemptsMillis.isEmpty() && this.recentAttemptsMillis.peekFirst() <= cutoff) {
                this.recentAttemptsMillis.removeFirst();
            }
            if (this.recentAttemptsMillis.size() >= this.maxLiveReplaysPerMinute) {
                return false;
            }
            this.recentAttemptsMillis.addLast(now);
            return true;
        }
    }
}
