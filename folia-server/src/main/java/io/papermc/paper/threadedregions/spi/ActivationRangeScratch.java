package io.papermc.paper.threadedregions.spi;

import io.papermc.paper.entity.activation.ActivationRange;
import io.papermc.paper.entity.activation.ActivationType;
import java.util.ArrayList;
import net.minecraft.world.entity.Entity;

/**
 * Per-region zero-allocation scratch state for {@link ActivationRange} stored in
 * {@link PaperRegionLocals#ACTIVATION_RANGE_SCRATCH} ({@code goldleaf-ADR-037},
 * {@code goldleaf-ADR-039}, {@code goldleaf-ADR-046}).
 *
 * <p>Releases retained player bounds and entity scratch arrays deterministically on shell reset,
 * merge, split, and teardown ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-046, goldleaf-ADR-037, goldleaf-ADR-039
 * @trace REGION-01, REGION-06, F-001, S-002
 */
public final class ActivationRangeScratch {

    private static final double[] EMPTY_BOUNDS = new double[0];

    private double[] playerBounds = EMPTY_BOUNDS;
    private final int[] rangeByType = new int[ActivationType.values().length];
    private final ArrayList<Entity> scratchEntities = new ArrayList<>();
    private final ActivationRange.ActivationEntityPredicate predicate = new ActivationRange.ActivationEntityPredicate();

    public double[] ensurePlayerBounds(final int needed) {
        if (this.playerBounds.length < needed) {
            this.playerBounds = new double[Math.max(needed, Math.max(64 * 6, this.playerBounds.length << 1))];
        }
        return this.playerBounds;
    }

    public int[] rangeByType() {
        return this.rangeByType;
    }

    public ArrayList<Entity> scratchEntities() {
        return this.scratchEntities;
    }

    public ActivationRange.ActivationEntityPredicate predicate() {
        return this.predicate;
    }

    public void reset() {
        this.playerBounds = EMPTY_BOUNDS;
        this.scratchEntities.clear();
        this.scratchEntities.trimToSize();
    }
}
