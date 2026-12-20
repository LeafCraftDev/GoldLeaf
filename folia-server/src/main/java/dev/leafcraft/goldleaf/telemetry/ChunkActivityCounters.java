package dev.leafcraft.goldleaf.telemetry;

/**
 * Delegating facade for {@link io.papermc.paper.spi.ChunkActivityCounters}
 * ({@code goldleaf-ADR-006} §1.2).
 */
public final class ChunkActivityCounters {

    private final io.papermc.paper.spi.ChunkActivityCounters delegate =
        new io.papermc.paper.spi.ChunkActivityCounters();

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
        this.delegate.recordRedstoneUpdate();
    }

    public void recordHopperTransfer() {
        this.delegate.recordHopperTransfer();
    }

    public void recordPistonMove() {
        this.delegate.recordPistonMove();
    }

    public void recordBlockGrowth() {
        this.delegate.recordBlockGrowth();
    }

    public void recordEntityTick() {
        this.delegate.recordEntityTick();
    }

    public long redstoneUpdates() {
        return this.delegate.redstoneUpdates();
    }

    public long hopperTransfers() {
        return this.delegate.hopperTransfers();
    }

    public long pistonMoves() {
        return this.delegate.pistonMoves();
    }

    public long blockGrowths() {
        return this.delegate.blockGrowths();
    }

    public long entityTicks() {
        return this.delegate.entityTicks();
    }

    public Snapshot snapshot() {
        final io.papermc.paper.spi.ChunkActivityCounters.Snapshot snap = this.delegate.snapshot();
        return new Snapshot(
            snap.redstoneUpdates(),
            snap.hopperTransfers(),
            snap.pistonMoves(),
            snap.blockGrowths(),
            snap.entityTicks()
        );
    }

    public void reset() {
        this.delegate.reset();
    }
}
