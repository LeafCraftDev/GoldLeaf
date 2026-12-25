package dev.leafcraft.goldleaf.compat.intake;

import java.util.AbstractSet;
import java.util.Collection;
import java.util.Iterator;
import org.jspecify.annotations.Nullable;

/**
 * Lock-free concurrent {@link java.util.Set} adapter preserving {@code null} element semantics
 * ({@code goldleaf-ADR-044} §4.1, {@code COMPAT-04}).
 */
public final class NullSafeConcurrentSet<E> extends AbstractSet<E> {

    private final NullSafeConcurrentMap<E, Boolean> backing;

    public NullSafeConcurrentSet() {
        this.backing = new NullSafeConcurrentMap<>();
    }

    public NullSafeConcurrentSet(final int initialCapacity) {
        this.backing = new NullSafeConcurrentMap<>(initialCapacity);
    }

    public NullSafeConcurrentSet(final Collection<? extends E> source) {
        this.backing = new NullSafeConcurrentMap<>();
        if (source != null) {
            addAll(source);
        }
    }

    @Override
    public int size() {
        return this.backing.size();
    }

    @Override
    public boolean isEmpty() {
        return this.backing.isEmpty();
    }

    @Override
    public boolean contains(final @Nullable Object o) {
        return this.backing.containsKey(o);
    }

    @Override
    public boolean add(final @Nullable E e) {
        return this.backing.putIfAbsent(e, Boolean.TRUE) == null;
    }

    @Override
    public boolean remove(final @Nullable Object o) {
        return this.backing.remove(o) != null;
    }

    @Override
    public void clear() {
        this.backing.clear();
    }

    @Override
    public Iterator<E> iterator() {
        return this.backing.keySet().iterator();
    }
}
