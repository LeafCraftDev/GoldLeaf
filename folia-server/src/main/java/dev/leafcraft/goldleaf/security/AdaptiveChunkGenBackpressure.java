package dev.leafcraft.goldleaf.security;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.scheduler.RegionChunkPacer;
import dev.leafcraft.goldleaf.telemetry.PostGcHeapOccupancyProbe;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleSupplier;

/**
 * Layer 2 adaptive per-player chunk-generation backpressure implementation
 * ({@code goldleaf-ADR-012} §1.1 &amp; §2.1).
 *
 * <p>Guarantees:
 * <ul>
 *   <li><strong>Zero effect below saturation:</strong> When {@code pendingGlobalGenQueue < watermark},
 *       returns {@code baseMaxGenerations} and {@code baseSendDistance} untouched.</li>
 *   <li><strong>Disk-read fairness:</strong> Only actual ungenerated chunks ({@code status != FULL})
 *       add to a player's rolling debt; players flying over pre-generated terrain keep zero debt
 *       and full send distance even when another account saturates the generator.</li>
 *   <li><strong>Smooth decay &amp; velocity priority:</strong> High-debt players smoothly pace down
 *       chunk-generation rate ({@code maxGenerationsThisTick}) without shrinking client view distance,
 *       rubber-banding, or altering movement physics, and recover automatically over
 *       {@code chunkGenDebtDecaySeconds}.</li>
 * </ul>
 * </p>
 */
public final class AdaptiveChunkGenBackpressure implements ChunkLoadBackpressurePolicy {

    public static final AdaptiveChunkGenBackpressure DEFAULT = new AdaptiveChunkGenBackpressure();

    private static final double DEBT_THRESHOLD_FOR_PACING = 64.0;
    private static final double MAX_DEBT_FOR_FLOOR = 320.0;

    private final DoubleSupplier heapOccupancySupplier;
    private final DoubleSupplier tenuredHeapOccupancySupplier;
    private final DoubleSupplier offHeapSlabOccupancySupplier;

    public AdaptiveChunkGenBackpressure() {
        this(
            AdaptiveChunkGenBackpressure::currentJvmHeapOccupancy,
            AdaptiveChunkGenBackpressure::currentTenuredHeapOccupancy,
            NativeOffHeapAllocator::globalBudgetOccupancyRatio
        );
    }

    AdaptiveChunkGenBackpressure(final DoubleSupplier heapOccupancySupplier) {
        this(heapOccupancySupplier, heapOccupancySupplier, () -> 0.0D);
    }

    /**
     * Creates an isolated instance backed by a caller-supplied heap-occupancy probe for
     * deterministic testing independent of live JUnit worker JVM heap usage.
     */
    public static AdaptiveChunkGenBackpressure withHeapOccupancySupplier(final DoubleSupplier heapOccupancySupplier) {
        return new AdaptiveChunkGenBackpressure(heapOccupancySupplier, heapOccupancySupplier, () -> 0.0D);
    }

    /**
     * Creates an isolated instance backed by caller-supplied heap and off-heap slab occupancy
     * probes for deterministic testing ({@code goldleaf-ADR-012}, {@code goldleaf-ADR-045}).
     */
    public static AdaptiveChunkGenBackpressure withOccupancySuppliers(
        final DoubleSupplier heapOccupancySupplier,
        final DoubleSupplier tenuredHeapOccupancySupplier,
        final DoubleSupplier offHeapSlabOccupancySupplier
    ) {
        return new AdaptiveChunkGenBackpressure(
            heapOccupancySupplier,
            tenuredHeapOccupancySupplier,
            offHeapSlabOccupancySupplier
        );
    }

    AdaptiveChunkGenBackpressure(
        final DoubleSupplier heapOccupancySupplier,
        final DoubleSupplier tenuredHeapOccupancySupplier
    ) {
        this(heapOccupancySupplier, tenuredHeapOccupancySupplier, () -> 0.0D);
    }

    AdaptiveChunkGenBackpressure(
        final DoubleSupplier heapOccupancySupplier,
        final DoubleSupplier tenuredHeapOccupancySupplier,
        final DoubleSupplier offHeapSlabOccupancySupplier
    ) {
        this.heapOccupancySupplier = Objects.requireNonNull(heapOccupancySupplier, "heapOccupancySupplier");
        this.tenuredHeapOccupancySupplier = Objects.requireNonNull(tenuredHeapOccupancySupplier, "tenuredHeapOccupancySupplier");
        this.offHeapSlabOccupancySupplier = Objects.requireNonNull(offHeapSlabOccupancySupplier, "offHeapSlabOccupancySupplier");
    }

    /**
     * Returns current JVM heap occupancy in {@code [0.0, 1.0]} using lock-free {@link Runtime}
     * counters (zero allocation, zero GC trigger; {@code S-005}).
     */
    public static double currentJvmHeapOccupancy() {
        final Runtime rt = Runtime.getRuntime();
        final long max = rt.maxMemory();
        if (max <= 0L || max == Long.MAX_VALUE) {
            return 0.0;
        }
        final long used = Math.max(0L, rt.totalMemory() - rt.freeMemory());
        return Math.min(1.0, (double) used / (double) max);
    }

    /**
     * Returns cached post-GC live-set heap occupancy in {@code [0.0, 1.0]} via
     * {@link PostGcHeapOccupancyProbe#global()}, preventing transient young-gen allocation
     * sawtooths and per-player JMX allocations ({@code S-005}).
     */
    public static double currentTenuredHeapOccupancy() {
        return PostGcHeapOccupancyProbe.global().sampleOccupancy();
    }

    /**
     * Returns {@code true} when backpressure is enabled and tenured JVM heap occupancy is at or above
     * {@code anti-exploit.chunk-gen-heap-soft-ratio}. Used to pause speculative GPU priming and
     * off-heap ReadCache promotions under genuine heap pressure.
     */
    public static boolean isHeapAboveSoftRatio() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.antiExploit == null || !cfg.antiExploit.chunkGenBackpressureEnabled) {
            return false;
        }
        return currentTenuredHeapOccupancy() >= cfg.antiExploit.chunkGenHeapSoftRatio;
    }

    private record DebtSnapshot(double value, long lastUpdateNanos) {
        static final DebtSnapshot ZERO = new DebtSnapshot(0.0, 0L);

        DebtSnapshot decayed(final long nowNanos, final long decayWindowNanos) {
            if (this.lastUpdateNanos == 0L) {
                return new DebtSnapshot(this.value, nowNanos);
            }
            final long elapsed = nowNanos - this.lastUpdateNanos;
            if (elapsed <= 0L) {
                return this;
            }
            double next = this.value;
            if (next > 0.0) {
                final double halfLives = (double) elapsed / (double) Math.max(1L, decayWindowNanos);
                next *= Math.pow(0.5, halfLives);
                if (next < 0.01) {
                    next = 0.0;
                }
            }
            return new DebtSnapshot(next, nowNanos);
        }
    }

    private final ConcurrentHashMap<UUID, AtomicReference<DebtSnapshot>> playerDebt = new ConcurrentHashMap<>();

    @Override
    public void recordNewChunkGenerations(final UUID playerId, final int newlyGeneratedChunks, final long nowNanos) {
        if (newlyGeneratedChunks <= 0) {
            return;
        }
        Objects.requireNonNull(playerId, "playerId");
        final long decayNanos = TimeUnit.SECONDS.toNanos(GoldLeafConfig.get().antiExploit.chunkGenDebtDecaySeconds);
        final AtomicReference<DebtSnapshot> ref =
            this.playerDebt.computeIfAbsent(playerId, ignored -> new AtomicReference<>(DebtSnapshot.ZERO));
        ref.updateAndGet(prev -> {
            final DebtSnapshot decayed = prev.decayed(nowNanos, decayNanos);
            return new DebtSnapshot(decayed.value() + newlyGeneratedChunks, decayed.lastUpdateNanos());
        });
    }

    @Override
    public PacingDecision evaluate(
        final UUID playerId,
        final int pendingGlobalGenQueue,
        final long baseMaxGenerations,
        final int baseSendDistance,
        final long nowNanos
    ) {
        return evaluate(playerId, pendingGlobalGenQueue, baseMaxGenerations, baseSendDistance, 0.0D, nowNanos);
    }

    /**
     * Evaluates effective generation-rate and send-distance pacing for {@code playerId},
     * composing global tenured-heap and generation-queue/debt fairness guards with the caller's
     * strictly region-local EWMA MSPT ({@code goldleaf-ADR-012}, {@code goldleaf-ADR-033}).
     * Because region MSPT is passed per-call rather than stored as a global peak, an overloaded
     * region never stalls explorers in independent healthy regions ({@code F-001}).
     */
    // Sonar java:S3065 false positive: Math.min(heapMaxGens, queuePacedMaxGens) compares two independent bounds.
    @SuppressWarnings("java:S3065")
    public PacingDecision evaluate(
        final UUID playerId,
        final int pendingGlobalGenQueue,
        final long baseMaxGenerations,
        final int baseSendDistance,
        final double regionEwmaMsptMs,
        final long nowNanos
    ) {
        Objects.requireNonNull(playerId, "playerId");
        final GoldLeafConfig.AntiExploit cfg = GoldLeafConfig.get().antiExploit;
        if (!cfg.chunkGenBackpressureEnabled) {
            return new PacingDecision(baseMaxGenerations, baseSendDistance, false);
        }

        // Tenured/Old-Gen heap-occupancy safety gate: prevents fast GPU/CPU terrain generation from
        // outrunning CPU FEATURES and chunk unloads into OutOfMemoryError while ignoring transient
        // JDK 25 Generational ZGC / G1 Young-Gen allocation bursts (goldleaf-ADR-012, goldleaf-ADR-037).
        final double heapRatio = this.tenuredHeapOccupancySupplier.getAsDouble();
        if (heapRatio >= cfg.chunkGenHeapHardRatio) {
            return new PacingDecision(0L, baseSendDistance, true);
        }
        long heapMaxGens = baseMaxGenerations;
        boolean heapPaced = false;
        if (heapRatio >= cfg.chunkGenHeapSoftRatio) {
            final double span = Math.max(0.01, cfg.chunkGenHeapHardRatio - cfg.chunkGenHeapSoftRatio);
            final double remainingFraction = Math.max(0.0, Math.min(1.0, (cfg.chunkGenHeapHardRatio - heapRatio) / span));
            heapMaxGens = baseMaxGenerations <= 0L
                ? 0L
                : Math.max(1L, Math.round(baseMaxGenerations * remainingFraction));
            heapPaced = true;
        }

        // Unified off-heap ActiveSlab occupancy + in-flight burst gate: caps aggregate in-flight
        // pending generation depth starting at 65% (256 -> 64 chunks), tapers rate across [75%, 85%),
        // and pauses at >= 85% so simultaneous explorer join bursts cannot overrun off-heap runway
        // (goldleaf-ADR-012, goldleaf-ADR-045, S-002, S-004).
        final double slabOcc = this.offHeapSlabOccupancySupplier.getAsDouble();
        final int maxPendingGen = RegionChunkPacer.computeOffHeapMaxPendingGen(slabOcc);
        if (maxPendingGen <= 0 || pendingGlobalGenQueue >= maxPendingGen) {
            return new PacingDecision(0L, baseSendDistance, true);
        }
        final double slabGenScale = RegionChunkPacer.computeOffHeapSlabGenScale(slabOcc);
        if (slabGenScale <= 0.0D) {
            return new PacingDecision(0L, baseSendDistance, true);
        }
        if (slabGenScale < 1.0D && baseMaxGenerations > 0L) {
            final long slabMaxGens = Math.max(1L, Math.round(baseMaxGenerations * slabGenScale));
            if (slabMaxGens < heapMaxGens) {
                heapMaxGens = slabMaxGens;
                heapPaced = true;
            }
        }

        // Strictly per-region EWMA MSPT gate (zero cross-region global peak): scales down fresh
        // chunk generation inside an overloaded region [30, 42) ms and pauses at >= 42 ms while
        // keeping disk loads and independent healthy regions unthrottled (goldleaf-ADR-012, ADR-033).
        final double msptScale = RegionChunkPacer.computeRegionGenMsptScale(regionEwmaMsptMs);
        if (msptScale <= 0.0D) {
            return new PacingDecision(0L, baseSendDistance, true);
        }
        if (msptScale < 1.0D && baseMaxGenerations > 0L) {
            final long msptMaxGens = Math.max(1L, Math.round(baseMaxGenerations * msptScale));
            if (msptMaxGens < heapMaxGens) {
                heapMaxGens = msptMaxGens;
                heapPaced = true;
            }
        }

        if (pendingGlobalGenQueue < cfg.chunkGenSaturationWatermark) {
            return new PacingDecision(heapMaxGens, baseSendDistance, heapPaced);
        }

        final AtomicReference<DebtSnapshot> ref = this.playerDebt.get(playerId);
        if (ref == null) {
            // Zero generation debt (e.g., player traversing pre-generated terrain): never penalize queue debt.
            return new PacingDecision(heapMaxGens, baseSendDistance, heapPaced);
        }

        final long decayNanos = TimeUnit.SECONDS.toNanos(cfg.chunkGenDebtDecaySeconds);
        final double currentDebt = ref.updateAndGet(prev -> prev.decayed(nowNanos, decayNanos)).value();
        if (currentDebt <= 0.0D) {
            return new PacingDecision(heapMaxGens, baseSendDistance, heapPaced);
        }

        final double queueFactor = (double) pendingGlobalGenQueue / (double) Math.max(1, cfg.chunkGenSaturationWatermark);
        final double effectiveThreshold = queueFactor >= 2.0D
            ? Math.max(1.0D, DEBT_THRESHOLD_FOR_PACING / queueFactor)
            : DEBT_THRESHOLD_FOR_PACING;
        if (currentDebt < effectiveThreshold) {
            return new PacingDecision(heapMaxGens, baseSendDistance, heapPaced);
        }

        final double pressureSpan = Math.max(1.0D, MAX_DEBT_FOR_FLOOR - effectiveThreshold);
        final double pressure = Math.min(1.0D, (currentDebt - effectiveThreshold) / pressureSpan);
        final double queueScale = Math.min(2.0D, queueFactor);
        final double severity = Math.min(1.0D, pressure * Math.min(1.0D, 0.5D + 0.5D * queueScale));

        final long queuePacedMaxGens = baseMaxGenerations <= 0L
            ? 0L
            : Math.max(1L, Math.round(baseMaxGenerations * (1.0 - 0.85 * severity)));
        return new PacingDecision(Math.min(heapMaxGens, queuePacedMaxGens), baseSendDistance, true);
    }

    @Override
    public long evaluateLoadCap(final UUID playerId, final long baseMaxLoads, final long nowNanos) {
        Objects.requireNonNull(playerId, "playerId");
        if (baseMaxLoads <= 0L) {
            return 0L;
        }
        final GoldLeafConfig cfgRoot = GoldLeafConfig.get();
        if (cfgRoot == null || cfgRoot.antiExploit == null || !cfgRoot.antiExploit.chunkGenBackpressureEnabled) {
            return baseMaxLoads;
        }
        final GoldLeafConfig.AntiExploit cfg = cfgRoot.antiExploit;
        // Gate loadQueue admissions on tenured/Old-Gen occupancy so tight-heap servers (-Xmx1G)
        // cannot stuff thousands of ProtoChunks into heap past G1's evacuation reserve while
        // ignoring transient Eden bursts on ample heaps (goldleaf-ADR-012, goldleaf-ADR-037).
        final double tenuredRatio = this.tenuredHeapOccupancySupplier.getAsDouble();
        if (tenuredRatio >= cfg.chunkGenHeapHardRatio) {
            return 0L;
        }
        long cappedLoads = baseMaxLoads;
        if (tenuredRatio >= cfg.chunkGenHeapSoftRatio) {
            final double span = Math.max(0.01, cfg.chunkGenHeapHardRatio - cfg.chunkGenHeapSoftRatio);
            final double remainingFraction = Math.max(0.0, Math.min(1.0, (cfg.chunkGenHeapHardRatio - tenuredRatio) / span));
            cappedLoads = Math.max(1L, Math.round(baseMaxLoads * remainingFraction));
        }
        // Gate loadQueue disk reloads on unified off-heap slab occupancy ([82%, 90%]) so disk reads
        // keep priority over fresh terrain generation ([75%, 85%]) while pausing before slab saturation
        // (goldleaf-ADR-012, goldleaf-ADR-045, S-002, S-004).
        final double slabLoadScale = RegionChunkPacer.computeOffHeapSlabLoadScale(
            this.offHeapSlabOccupancySupplier.getAsDouble()
        );
        if (slabLoadScale <= 0.0D) {
            return 0L;
        }
        if (slabLoadScale < 1.0D) {
            final long slabMaxLoads = Math.max(1L, Math.round(baseMaxLoads * slabLoadScale));
            cappedLoads = Math.min(cappedLoads, slabMaxLoads);
        }
        return cappedLoads;
    }

    /**
     * Trajectory-aware chunk priority comparator score ({@code goldleaf-ADR-012} §2.1): favors
     * chunks aligned with a moving elytra flyer's velocity vector over chunks behind them when
     * under backpressure. Lower score = higher priority.
     */
    public static double velocityAdjustedChunkPriority(
        final int playerChunkX,
        final int playerChunkZ,
        final double velocityX,
        final double velocityZ,
        final int targetChunkX,
        final int targetChunkZ
    ) {
        final double dx = targetChunkX - playerChunkX;
        final double dz = targetChunkZ - playerChunkZ;
        final double distSq = dx * dx + dz * dz;
        final double speed = Math.hypot(velocityX, velocityZ);
        if (speed < 0.05 || distSq == 0.0) {
            return distSq;
        }
        final double dot = (dx * velocityX + dz * velocityZ) / (Math.sqrt(distSq) * speed);
        // Ahead (dot -> +1): up to 40% priority boost; behind (dot -> -1): 40% penalty
        return distSq * (1.0 - 0.4 * dot);
    }

    @Override
    public void onPlayerQuit(final UUID playerId) {
        if (playerId != null) {
            this.playerDebt.remove(playerId);
        }
    }

    public int trackedPlayers() {
        return this.playerDebt.size();
    }

    public void clear() {
        this.playerDebt.clear();
    }
}
