package io.papermc.paper.spi;

/**
 * Lazily allocated per-{@code LevelChunk} monotonic primitive activity counter sidecar
 * ({@code goldleaf-ADR-006} §1.2).
 *
 * <p>Incremented inline on the owning region thread with zero boxing and zero Bukkit event
 * allocation. Counters are strictly cumulative and read non-destructively via {@link #snapshot()}
 * so independent consumers never steal counts from one another. Cleared only on chunk unload
 * ({@code S-002}).</p>
 */
public final class ChunkActivityCounters {

    private long redstoneUpdates;
    private long hopperTransfers;
    private long pistonMoves;
    private long blockGrowths;
    private long entityTicks;

    public record Snapshot(
        long redstoneUpdates,
        long hopperTransfers,
        long pistonMoves,
        long blockGrowths,
        long entityTicks
    ) {
        public boolean isEmpty() {
            return this.redstoneUpdates == 0L
                && this.hopperTransfers == 0L
                && this.pistonMoves == 0L
                && this.blockGrowths == 0L
                && this.entityTicks == 0L;
        }
    }

    public void recordRedstoneUpdate() {
        this.redstoneUpdates++;
    }

    public void recordHopperTransfer() {
        this.hopperTransfers++;
    }

    public void recordPistonMove() {
        this.pistonMoves++;
    }

    public void recordBlockGrowth() {
        this.blockGrowths++;
    }

    public void recordEntityTick() {
        this.entityTicks++;
    }

    public long redstoneUpdates() {
        return this.redstoneUpdates;
    }

    public long hopperTransfers() {
        return this.hopperTransfers;
    }

    public long pistonMoves() {
        return this.pistonMoves;
    }

    public long blockGrowths() {
        return this.blockGrowths;
    }

    public long entityTicks() {
        return this.entityTicks;
    }

    /**
     * Captures a non-destructive immutable snapshot of the cumulative primitive counters without
     * mutating or clearing any counter state.
     *
     * @return immutable cumulative activity counter snapshot
     */
    public Snapshot snapshot() {
        return new Snapshot(
            this.redstoneUpdates,
            this.hopperTransfers,
            this.pistonMoves,
            this.blockGrowths,
            this.entityTicks
        );
    }

    public void reset() {
        this.redstoneUpdates = 0L;
        this.hopperTransfers = 0L;
        this.pistonMoves = 0L;
        this.blockGrowths = 0L;
        this.entityTicks = 0L;
    }
}
