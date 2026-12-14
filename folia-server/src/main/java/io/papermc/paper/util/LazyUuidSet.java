package io.papermc.paper.util;

import java.util.AbstractSet;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Zero-backing-array lazy {@link java.util.Set} of {@link UUID}s that defers allocating an
 * underlying {@link HashSet} until the first {@link #add(UUID)} mutation ({@code goldleaf-ADR-037}).
 *
 * <p>Preserves full mutable {@code Set<UUID>} and Bukkit/NMS field compatibility for
 * {@code LivingEntity#collidableExemptions} while avoiding an eager {@code HashSet} + table array
 * on every idle entity.</p>
 */
public final class LazyUuidSet extends AbstractSet<UUID> {

    private static final int INITIAL_CAPACITY = 4;

    private @Nullable Set<UUID> delegate;

    @Override
    public int size() {
        return this.delegate == null ? 0 : this.delegate.size();
    }

    @Override
    public boolean isEmpty() {
        return this.delegate == null || this.delegate.isEmpty();
    }

    @Override
    public boolean contains(final @Nullable Object o) {
        return this.delegate != null && this.delegate.contains(o);
    }

    @Override
    public Iterator<UUID> iterator() {
        return this.delegate == null ? Collections.emptyIterator() : this.delegate.iterator();
    }

    @Override
    public boolean add(final UUID uuid) {
        Set<UUID> set = this.delegate;
        if (set == null) {
            set = new HashSet<>(INITIAL_CAPACITY);
            this.delegate = set;
        }
        return set.add(uuid);
    }

    @Override
    public boolean remove(final @Nullable Object o) {
        return this.delegate != null && this.delegate.remove(o);
    }

    @Override
    public void clear() {
        if (this.delegate != null) {
            this.delegate.clear();
        }
    }

    /**
     * Returns whether the internal backing {@link HashSet} has been materialized.
     *
     * @return {@code true} if the internal backing set has been allocated
     */
    public boolean isMaterialized() {
        return this.delegate != null;
    }
}
