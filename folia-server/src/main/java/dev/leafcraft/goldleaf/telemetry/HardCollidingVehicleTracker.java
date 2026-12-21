package dev.leafcraft.goldleaf.telemetry;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bounded proximity auto-tracker for hard-colliding solid-floor entities ({@code Boat}/{@code ChestBoat},
 * {@code Shulker}, {@code AbstractMinecart}) ({@code goldleaf-ADR-056} {@code KTELEM-02},
 * {@code REQ-GL-OPS-010}).
 *
 * <p>Auto-enrolls nearby solid-floor vehicles within {@code hard-colliding-vehicle-radius-blocks}
 * under {@code max-tracked-non-player-actors} (never evicting player rings) and auto-unenrolls
 * departed or removed vehicles deterministically ({@code S-002}, {@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-056
 * @governedBy goldleaf-ADR-053
 * @governedBy ADR-115
 * @trace REQ-GL-OPS-010
 * @trace S-002
 * @trace S-004
 */
public final class HardCollidingVehicleTracker implements AutoCloseable {

    private static final long DEFAULT_DEPARTURE_TTL_NANOS = 2_000_000_000L; // 2 s without proximity heartbeat

    private final GoldLeafKinematicTelemetryService service;
    private final long departureTtlNanos;
    private final ConcurrentHashMap<UUID, Long> trackedVehiclesLastSeenNanos = new ConcurrentHashMap<>();

    public HardCollidingVehicleTracker(final GoldLeafKinematicTelemetryService service) {
        this(service, DEFAULT_DEPARTURE_TTL_NANOS);
    }

    public HardCollidingVehicleTracker(
        final GoldLeafKinematicTelemetryService service,
        final long departureTtlNanos
    ) {
        this.service = Objects.requireNonNull(service, "service");
        if (departureTtlNanos <= 0L) {
            throw new IllegalArgumentException("departureTtlNanos must be > 0");
        }
        this.departureTtlNanos = departureTtlNanos;
    }

    /**
     * Observes a hard-colliding vehicle at {@code distanceSq} from a tracked player: enrolls and
     * records its hitbox sample when within configured radius, or unenrolls it immediately on
     * departure ({@code KTELEM-02}, {@code S-002}).
     *
     * @return {@code true} if the vehicle is currently tracked after this observation
     */
    public boolean observeVehicle(
        final UUID vehicleUuid,
        final double distanceSq,
        final long sampleNanoTime,
        final double minX,
        final double minY,
        final double minZ,
        final double maxX,
        final double maxY,
        final double maxZ
    ) {
        Objects.requireNonNull(vehicleUuid, "vehicleUuid");
        if (!this.service.isKinematicTelemetryActive()) {
            return false;
        }
        final boolean enrolled = this.service.maybeAutoTrackHardCollidingVehicle(vehicleUuid, distanceSq);
        if (!enrolled) {
            if (this.trackedVehiclesLastSeenNanos.remove(vehicleUuid) != null) {
                this.service.unenrollActor(vehicleUuid);
            }
            return false;
        }
        this.trackedVehiclesLastSeenNanos.put(vehicleUuid, sampleNanoTime);
        final int slot = this.service.actorSlotFor(vehicleUuid);
        if (slot > 0) {
            this.service.recordHitboxSample(slot, sampleNanoTime, minX, minY, minZ, maxX, maxY, maxZ);
            return true;
        }
        return false;
    }

    /** Deterministically unenrolls a removed vehicle entity ({@code S-002}). */
    public void onEntityRemoved(final UUID vehicleUuid) {
        if (vehicleUuid != null && this.trackedVehiclesLastSeenNanos.remove(vehicleUuid) != null) {
            this.service.unenrollActor(vehicleUuid);
        }
    }

    /** Sweeps vehicles that have not been observed near any player within {@code departureTtlNanos}. */
    public int pruneDeparted(final long nowNanoTime) {
        int removed = 0;
        for (final var entry : this.trackedVehiclesLastSeenNanos.entrySet()) {
            if (nowNanoTime - entry.getValue() > this.departureTtlNanos
                && this.trackedVehiclesLastSeenNanos.remove(entry.getKey(), entry.getValue())) {
                this.service.unenrollActor(entry.getKey());
                removed++;
            }
        }
        return removed;
    }

    public int trackedVehicleCount() {
        return this.trackedVehiclesLastSeenNanos.size();
    }

    @Override
    public void close() {
        for (final UUID uuid : this.trackedVehiclesLastSeenNanos.keySet()) {
            this.service.unenrollActor(uuid);
        }
        this.trackedVehiclesLastSeenNanos.clear();
    }
}
