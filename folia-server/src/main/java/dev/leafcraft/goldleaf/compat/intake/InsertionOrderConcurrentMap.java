package dev.leafcraft.goldleaf.compat.intake;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.StampedLock;
import org.jspecify.annotations.Nullable;

/**
 * Insertion-order-preserving concurrent {@link Map} adapter supporting {@code null} keys/values
 * and non-{@link Comparable} keys ({@code goldleaf-ADR-044} §4.1, {@code COMPAT-04}).
 *
 * <p>Substituted strictly for non-LRU interface-typed {@code java.util.Map} fields initialized
 * with {@link LinkedHashMap}, avoiding the order corruption and {@link ClassCastException} bugs of
 * {@code ConcurrentSkipListMap}. Uses optimistic reads on {@link StampedLock} and snapshot
 * iterators so concurrent readers never throw {@link java.util.ConcurrentModificationException}.</p>
 */
public final class InsertionOrderConcurrentMap<K, V> extends AbstractMap<K, V> {

    private final LinkedHashMap<K, V> backing;
    private final StampedLock lock = new StampedLock();

    public InsertionOrderConcurrentMap() {
        this.backing = new LinkedHashMap<>();
    }

    public InsertionOrderConcurrentMap(final int initialCapacity) {
        this.backing = new LinkedHashMap<>(Math.max(16, initialCapacity));
    }

    public InsertionOrderConcurrentMap(final Map<? extends K, ? extends V> source) {
        this.backing = new LinkedHashMap<>();
        if (source != null) {
            putAll(source);
        }
    }

    @Override
    public int size() {
        long stamp = this.lock.tryOptimisticRead();
        int s = this.backing.size();
        if (!this.lock.validate(stamp)) {
            stamp = this.lock.readLock();
            try {
                s = this.backing.size();
            } finally {
                this.lock.unlockRead(stamp);
            }
        }
        return s;
    }

    @Override
    public boolean isEmpty() {
        return size() == 0;
    }

    @Override
    public boolean containsKey(final @Nullable Object key) {
        final long stamp = this.lock.readLock();
        try {
            return this.backing.containsKey(key);
        } finally {
            this.lock.unlockRead(stamp);
        }
    }

    @Override
    public @Nullable V get(final @Nullable Object key) {
        final long stamp = this.lock.readLock();
        try {
            return this.backing.get(key);
        } finally {
            this.lock.unlockRead(stamp);
        }
    }

    @Override
    public @Nullable V put(final @Nullable K key, final @Nullable V value) {
        final long stamp = this.lock.writeLock();
        try {
            return this.backing.put(key, value);
        } finally {
            this.lock.unlockWrite(stamp);
        }
    }

    @Override
    public @Nullable V remove(final @Nullable Object key) {
        final long stamp = this.lock.writeLock();
        try {
            return this.backing.remove(key);
        } finally {
            this.lock.unlockWrite(stamp);
        }
    }

    @Override
    public void clear() {
        final long stamp = this.lock.writeLock();
        try {
            this.backing.clear();
        } finally {
            this.lock.unlockWrite(stamp);
        }
    }

    @Override
    public Set<Entry<K, V>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Entry<K, V>> iterator() {
                final List<Entry<K, V>> snapshot;
                final long stamp = InsertionOrderConcurrentMap.this.lock.readLock();
                try {
                    snapshot = new ArrayList<>(InsertionOrderConcurrentMap.this.backing.size());
                    for (final Entry<K, V> e : InsertionOrderConcurrentMap.this.backing.entrySet()) {
                        snapshot.add(new SimpleImmutableEntry<>(e.getKey(), e.getValue()));
                    }
                } finally {
                    InsertionOrderConcurrentMap.this.lock.unlockRead(stamp);
                }
                return snapshot.iterator();
            }

            @Override
            public int size() {
                return InsertionOrderConcurrentMap.this.size();
            }
        };
    }
}
