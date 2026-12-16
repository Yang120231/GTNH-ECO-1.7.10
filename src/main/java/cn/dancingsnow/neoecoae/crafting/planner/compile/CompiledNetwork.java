package cn.dancingsnow.neoecoae.crafting.planner.compile;

import java.util.List;
import java.util.Map;
import java.util.Set;

import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;
import cn.dancingsnow.neoecoae.platform.jdk.JdkCompat;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;

@com.github.bsideup.jabel.Desugar
public record CompiledNetwork(AEKey goal, Map<AEKey, List<CompiledPattern>> producers, Set<AEKey> emittable,
    int reachablePatternCount, int edgeCount, Map<AEKey, List<CompiledPattern>> fastProducers, boolean multiplePaths,
    boolean materialRoute) {

    public CompiledNetwork(AEKey goal, Map<AEKey, List<CompiledPattern>> producers, Set<AEKey> emittable,
        int reachablePatternCount, int edgeCount) {
        this(goal, producers, emittable, reachablePatternCount, edgeCount, JdkCompat.mapOf(), false, false);
    }

    public CompiledNetwork {
        // Tables frozen by an earlier construction are already copied and classified; reuse them as they are.
        if (producers instanceof Frozen<?, ?>table && table.fast == fastProducers && table.emittable == emittable) {
            multiplePaths = table.multiplePaths;
        } else {
            Map<AEKey, List<CompiledPattern>> all = new Object2ObjectLinkedOpenHashMap<>(producers.size());
            Map<AEKey, List<CompiledPattern>> fast = new Object2ObjectLinkedOpenHashMap<>(producers.size());
            multiplePaths = false;
            for (var entry : producers.entrySet()) {
                List<CompiledPattern> patterns = JdkCompat.listCopyOf(entry.getValue());
                all.put(entry.getKey(), patterns);
                fast.put(
                    entry.getKey(),
                    patterns.stream()
                        .filter(CompiledPattern::fastSupported)
                        .collect(JdkCompat.toList()));
                multiplePaths |= patterns.size() > 1;
            }
            fastProducers = java.util.Collections.unmodifiableMap(fast);
            emittable = JdkCompat.setCopyOf(emittable);
            producers = new Frozen<>(all, fastProducers, emittable, multiplePaths);
        }
    }

    /**
     * The same immutable producer tables rooted at another goal. Unlike the public constructors this does not copy
     * or re-classify every producer of the network, so per-goal views of one filtered network stay cheap.
     */
    public CompiledNetwork withGoal(AEKey newGoal) {
        if (newGoal.equals(goal)) return this;
        return new CompiledNetwork(
            newGoal,
            producers,
            emittable,
            reachablePatternCount,
            edgeCount,
            fastProducers,
            multiplePaths,
            materialRoute);
    }

    public Set<AEKey> keys() {
        return producers.keySet();
    }

    public List<CompiledPattern> producersOf(AEKey key) {
        return producers.getOrDefault(key, JdkCompat.listOf());
    }

    public List<CompiledPattern> fastProducersOf(AEKey key) {
        return fastProducers.getOrDefault(key, JdkCompat.listOf());
    }

    /** Read-only producer table owned by a compiled network; its type marks it as already normalized. */
    private static final class Frozen<K, V> extends java.util.AbstractMap<K, V> {

        private final Map<K, V> delegate;

        private final Map<K, V> fast;
        private final Set<AEKey> emittable;
        private final boolean multiplePaths;

        Frozen(Map<K, V> delegate, Map<K, V> fast, Set<AEKey> emittable, boolean multiplePaths) {
            this.fast = fast;
            this.emittable = emittable;
            this.multiplePaths = multiplePaths;
            this.delegate = java.util.Collections.unmodifiableMap(delegate);
        }

        @Override
        public int size() {
            return delegate.size();
        }

        @Override
        public boolean isEmpty() {
            return delegate.isEmpty();
        }

        @Override
        public boolean containsKey(Object key) {
            return delegate.containsKey(key);
        }

        @Override
        public boolean containsValue(Object value) {
            return delegate.containsValue(value);
        }

        @Override
        public V get(Object key) {
            return delegate.get(key);
        }

        @Override
        public V getOrDefault(Object key, V defaultValue) {
            return delegate.getOrDefault(key, defaultValue);
        }

        @Override
        public Set<K> keySet() {
            return delegate.keySet();
        }

        @Override
        public java.util.Collection<V> values() {
            return delegate.values();
        }

        @Override
        public Set<Entry<K, V>> entrySet() {
            return delegate.entrySet();
        }

        @Override
        public void forEach(java.util.function.BiConsumer<? super K, ? super V> action) {
            delegate.forEach(action);
        }

        @Override
        public boolean equals(Object o) {
            return o == this || delegate.equals(o);
        }

        @Override
        public int hashCode() {
            return delegate.hashCode();
        }
    }
}
