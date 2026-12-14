package dev.leafcraft.goldleaf.compat.intake;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * Lock-free concurrent {@link Map} adapter preserving {@code null} key and {@code null} value
 * semantics via internal sentinel tokens ({@code goldleaf-ADR-044} §4.1, {@code COMPAT-04}).
 *
 * <p>Substituted on intake strictly for interface-typed {@code java.util.Map} fields initialized
 * with {@code HashMap}, avoiding the {@link NullPointerException} regressions caused by naive
 * {@link ConcurrentHashMap} replacement.</p>
 */
public final class NullSafeConcurrentMap<K, V> extends AbstractMap<K, V> {

    private static final Object NULL_KEY = new Object();
    private static final Object NULL_VALUE = new Object();

    private final ConcurrentHashMap<Object, Object> delegate;

    public NullSafeConcurrentMap() {
        this.delegate = new ConcurrentHashMap<>();
    }

    public NullSafeConcurrentMap(final int initialCapacity) {
        this.delegate = new ConcurrentHashMap<>(Math.max(16, initialCapacity));
    }

    public NullSafeConcurrentMap(final Map<? extends K, ? extends V> source) {
        this.delegate = new ConcurrentHashMap<>();
        if (source != null) {
            putAll(source);
        }
    }

    private static Object maskKey(final @Nullable Object key) {
        return key == null ? NULL_KEY : key;
    }

    @SuppressWarnings("unchecked")
    private static <K> @Nullable K unmaskKey(final Object raw) {
        return raw == NULL_KEY ? null : (K) raw;
    }

    private static Object maskValue(final @Nullable Object value) {
        return value == null ? NULL_VALUE : value;
    }

    @SuppressWarnings("unchecked")
    private static <V> @Nullable V unmaskValue(final @Nullable Object raw) {
        return (raw == null || raw == NULL_VALUE) ? null : (V) raw;
    }

    @Override
    public int size() {
        return this.delegate.size();
    }

    @Override
    public boolean isEmpty() {
        return this.delegate.isEmpty();
    }

    @Override
    public boolean containsKey(final @Nullable Object key) {
        return this.delegate.containsKey(maskKey(key));
    }

    @Override
    public boolean containsValue(final @Nullable Object value) {
        return this.delegate.containsValue(maskValue(value));
    }

    @Override
    public @Nullable V get(final @Nullable Object key) {
        return unmaskValue(this.delegate.get(maskKey(key)));
    }

    @Override
    public @Nullable V put(final @Nullable K key, final @Nullable V value) {
        return unmaskValue(this.delegate.put(maskKey(key), maskValue(value)));
    }

    @Override
    public @Nullable V putIfAbsent(final @Nullable K key, final @Nullable V value) {
        return unmaskValue(this.delegate.putIfAbsent(maskKey(key), maskValue(value)));
    }

    @Override
    public @Nullable V remove(final @Nullable Object key) {
        return unmaskValue(this.delegate.remove(maskKey(key)));
    }

    @Override
    public boolean remove(final @Nullable Object key, final @Nullable Object value) {
        return this.delegate.remove(maskKey(key), maskValue(value));
    }

    @Override
    public void clear() {
        this.delegate.clear();
    }

    @Override
    public Set<Entry<K, V>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Entry<K, V>> iterator() {
                final Iterator<Entry<Object, Object>> it = NullSafeConcurrentMap.this.delegate.entrySet().iterator();
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        return it.hasNext();
                    }

                    @Override
                    public Entry<K, V> next() {
                        final Entry<Object, Object> raw = it.next();
                        return new Entry<>() {
                            @Override
                            public @Nullable K getKey() {
                                return unmaskKey(raw.getKey());
                            }

                            @Override
                            public @Nullable V getValue() {
                                return unmaskValue(raw.getValue());
                            }

                            @Override
                            public @Nullable V setValue(final @Nullable V value) {
                                return unmaskValue(raw.setValue(maskValue(value)));
                            }

                            @Override
                            public boolean equals(final @Nullable Object o) {
                                if (!(o instanceof Entry<?, ?> other)) {
                                    return false;
                                }
                                return Objects.equals(getKey(), other.getKey())
                                    && Objects.equals(getValue(), other.getValue());
                            }

                            @Override
                            public int hashCode() {
                                return Objects.hashCode(getKey()) ^ Objects.hashCode(getValue());
                            }
                        };
                    }

                    @Override
                    public void remove() {
                        it.remove();
                    }
                };
            }

            @Override
            public int size() {
                return NullSafeConcurrentMap.this.delegate.size();
            }
        };
    }
}
