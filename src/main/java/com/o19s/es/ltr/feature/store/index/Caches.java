/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright [2017] Wikimedia Foundation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.o19s.es.ltr.feature.store.index;

import java.io.IOException;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.lucene.util.Accountable;
import org.apache.lucene.util.RamUsageEstimator;
import org.opensearch.common.CheckedFunction;
import org.opensearch.common.cache.Cache;
import org.opensearch.common.cache.CacheBuilder;
import org.opensearch.common.settings.Setting;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.unit.TimeValue;
import org.opensearch.core.common.unit.ByteSizeValue;
import org.opensearch.monitor.jvm.JvmInfo;
import org.opensearch.threadpool.ThreadPool;

import com.o19s.es.ltr.feature.Feature;
import com.o19s.es.ltr.feature.FeatureSet;
import com.o19s.es.ltr.feature.store.CompiledLtrModel;

/**
 * Store various caches used by the plugin
 */
public class Caches {
    private static final Logger logger = LogManager.getLogger(Caches.class);

    static final String MAX_MEM_KEY = "ltr.caches.max_mem";
    public static final Setting<ByteSizeValue> LTR_CACHE_MEM_SETTING;
    public static final Setting<TimeValue> LTR_CACHE_EXPIRE_AFTER_WRITE = Setting
        .timeSetting(
            "ltr.caches.expire_after_write",
            TimeValue.timeValueHours(1),
            TimeValue.timeValueNanos(0),
            Setting.Property.NodeScope,
            Setting.Property.Dynamic
        );
    public static final Setting<TimeValue> LTR_CACHE_EXPIRE_AFTER_READ = Setting
        .timeSetting(
            "ltr.caches.expire_after_read",
            TimeValue.timeValueHours(1),
            TimeValue.timeValueNanos(0),
            Setting.Property.NodeScope,
            Setting.Property.Dynamic
        );

    // Expiry cannot be changed on a built Cache, so changing it swaps in new instances (see rebuild()).
    private volatile Cache<CacheKey, Feature> featureCache;
    private volatile Cache<CacheKey, FeatureSet> featureSetCache;
    private volatile Cache<CacheKey, CompiledLtrModel> modelCache;

    /**
     * The limit bounds each of the three caches (feature, feature set, model) independently, so the real
     * per-node ceiling is {@code 3 * max_mem}. There is no aggregate cap; {@link org.opensearch.ltr.breaker.LTRCircuitBreakerService}
     * guards overall JVM usage but does not bound these caches. Above this fraction of heap the aggregate is
     * logged as a warning, since the value is operator-controlled and this is almost certainly larger than intended.
     */
    static final double AGGREGATE_HEAP_WARN_FRACTION = 0.25;

    static ByteSizeValue defaultMaxMem(long heapBytes) {
        long tenMb = RamUsageEstimator.ONE_MB * 10;
        return new ByteSizeValue(Math.min(heapBytes / 10, Math.max(heapBytes / 100, tenMb)));
    }

    static {
        LTR_CACHE_MEM_SETTING = new Setting<>(
            new Setting.SimpleKey(MAX_MEM_KEY),
            // getStringRep, not toString: the latter rounds to one decimal and the parser rejects fractions.
            (s) -> defaultMaxMem(JvmInfo.jvmInfo().getMem().getHeapMax().getBytes()).getStringRep(),
            new Setting.MemorySizeValueParser(MAX_MEM_KEY),
            Caches::validateMaxMem,
            Setting.Property.NodeScope,
            Setting.Property.Dynamic
        );
    }

    /**
     * {@link ByteSizeValue} accepts the unit-less value -1, which {@link Cache#setMaximumWeight} then
     * rejects. Validating here fails the update request instead of failing later on every node.
     */
    private static void validateMaxMem(ByteSizeValue value) {
        if (value.getBytes() < 0) {
            throw new IllegalArgumentException(MAX_MEM_KEY + " must not be negative");
        }
    }

    private final Map<String, PerStoreStats> perStoreStats = new ConcurrentHashMap<>();
    private volatile ByteSizeValue maxWeight;
    private volatile TimeValue expireAfterWrite;
    private volatile TimeValue expireAfterAccess;
    private volatile ThreadPool threadPool;
    /**
     * Identifies the current set of caches. Stats accounting is only applied for the current generation, so
     * entries that land in, or are removed from, a replaced cache cannot skew {@code perStoreStats}. The lock
     * makes "check generation, then update stats" atomic with respect to a rebuild clearing the stats.
     */
    private volatile Object generation = new Object();
    private final ReadWriteLock statsLock = new ReentrantReadWriteLock();

    public Caches(TimeValue expAfterWrite, TimeValue expAfterAccess, ByteSizeValue maxWeight) {
        this.expireAfterWrite = expAfterWrite;
        this.expireAfterAccess = expAfterAccess;
        this.maxWeight = maxWeight;
        this.featureCache = buildFeatureCache(generation);
        this.featureSetCache = buildFeatureSetCache(generation);
        this.modelCache = buildModelCache(generation);
        warnIfAggregateExceedsHeap(maxWeight);
    }

    private Cache<CacheKey, Feature> buildFeatureCache(Object gen) {
        return configCache(CacheBuilder.<CacheKey, Feature>builder(), expireAfterWrite, expireAfterAccess, maxWeight)
            .weigher(Caches::weigther)
            .removalListener((l) -> this.onRemove(gen, l.getKey(), l.getValue()))
            .build();
    }

    private Cache<CacheKey, FeatureSet> buildFeatureSetCache(Object gen) {
        return configCache(CacheBuilder.<CacheKey, FeatureSet>builder(), expireAfterWrite, expireAfterAccess, maxWeight)
            .weigher(Caches::weigther)
            .removalListener((l) -> this.onRemove(gen, l.getKey(), l.getValue()))
            .build();
    }

    private Cache<CacheKey, CompiledLtrModel> buildModelCache(Object gen) {
        return configCache(CacheBuilder.<CacheKey, CompiledLtrModel>builder(), expireAfterWrite, expireAfterAccess, maxWeight)
            .weigher((s, w) -> w.ramBytesUsed())
            .removalListener((l) -> this.onRemove(gen, l.getKey(), l.getValue()))
            .build();
    }

    /** Evicting down to a smaller limit can take a while, so keep it off the cluster applier thread. */
    public void setThreadPool(ThreadPool threadPool) {
        this.threadPool = threadPool;
    }

    /**
     * Applies a new per-cache memory limit in place. Entries are kept when growing; when shrinking, the
     * caches evict down to the new limit. The limit applies to each of the three caches independently, so
     * the aggregate ceiling this establishes is {@code 3 * newMaxMem}.
     */
    public synchronized void setMaxMem(ByteSizeValue newMaxMem) {
        long previous = maxWeight.getBytes();
        if (newMaxMem.getBytes() == previous) {
            return;
        }
        maxWeight = newMaxMem;
        featureCache.setMaximumWeight(newMaxMem.getBytes());
        featureSetCache.setMaximumWeight(newMaxMem.getBytes());
        modelCache.setMaximumWeight(newMaxMem.getBytes());
        logger.info("{} updated from [{}] to [{}] per cache", MAX_MEM_KEY, new ByteSizeValue(previous), newMaxMem);
        warnIfAggregateExceedsHeap(newMaxMem);
        if (newMaxMem.getBytes() < previous) {
            if (threadPool != null) {
                threadPool.executor(ThreadPool.Names.GENERIC).execute(this::refresh);
            } else {
                refresh();
            }
        }
    }

    /**
     * Applies a new expire-after-write interval. The underlying cache cannot change expiry in place, so all
     * three caches are replaced and start empty; per-cache hit, miss and eviction counters restart at zero.
     */
    public synchronized void setExpireAfterWrite(TimeValue newValue) {
        if (newValue.equals(expireAfterWrite)) {
            return;
        }
        logger.info("{} updated from [{}] to [{}]", "ltr.caches.expire_after_write", expireAfterWrite, newValue);
        expireAfterWrite = newValue;
        rebuild();
    }

    /** See {@link #setExpireAfterWrite(TimeValue)}; the same rebuild applies. */
    public synchronized void setExpireAfterAccess(TimeValue newValue) {
        if (newValue.equals(expireAfterAccess)) {
            return;
        }
        logger.info("{} updated from [{}] to [{}]", "ltr.caches.expire_after_read", expireAfterAccess, newValue);
        expireAfterAccess = newValue;
        rebuild();
    }

    /**
     * Replaces all three caches and resets the per-store stats. The old caches are invalidated for hygiene, but
     * their removal listeners are ignored because they belong to a past generation; the stats are cleared
     * outright instead. Loads still in flight against an old cache are likewise ignored (see {@link #cacheLoad}).
     */
    private void rebuild() {
        Cache<CacheKey, Feature> oldFeatures = featureCache;
        Cache<CacheKey, FeatureSet> oldFeatureSets = featureSetCache;
        Cache<CacheKey, CompiledLtrModel> oldModels = modelCache;
        statsLock.writeLock().lock();
        try {
            Object newGeneration = new Object();
            featureCache = buildFeatureCache(newGeneration);
            featureSetCache = buildFeatureSetCache(newGeneration);
            modelCache = buildModelCache(newGeneration);
            generation = newGeneration;
            perStoreStats.clear();
        } finally {
            statsLock.writeLock().unlock();
        }
        oldFeatures.invalidateAll();
        oldFeatureSets.invalidateAll();
        oldModels.invalidateAll();
    }

    /**
     * The limit is not an allocation; it only caps how much each cache may hold. It is operator-controlled and
     * intentionally not bounded, so a large value is accepted, but {@code 3 * max_mem} above a sizable fraction
     * of heap is almost certainly a misconfiguration and is worth surfacing.
     */
    private static void warnIfAggregateExceedsHeap(ByteSizeValue perCacheLimit) {
        long heapMax = JvmInfo.jvmInfo().getMem().getHeapMax().getBytes();
        if (heapMax <= 0) {
            return;
        }
        long aggregate = perCacheLimit.getBytes() * 3;
        if (aggregate > heapMax * AGGREGATE_HEAP_WARN_FRACTION) {
            logger
                .warn(
                    "{} is [{}] per cache; the three LTR caches together may use up to [{}], which is over {}% of the [{}] heap. "
                        + "This is not pre-allocated and the circuit breaker still guards the JVM, but verify this value is intended.",
                    MAX_MEM_KEY,
                    perCacheLimit,
                    new ByteSizeValue(aggregate),
                    (int) (AGGREGATE_HEAP_WARN_FRACTION * 100),
                    new ByteSizeValue(heapMax)
                );
        }
    }

    private void refresh() {
        featureCache.refresh();
        featureSetCache.refresh();
        modelCache.refresh();
    }

    public static long weigther(CacheKey key, Object data) {
        if (data instanceof Accountable) {
            return ((Accountable) data).ramBytesUsed();
        }
        return 1;
    }

    private <K, V> CacheBuilder<K, V> configCache(
        CacheBuilder<K, V> builder,
        TimeValue expireAfterWrite,
        TimeValue expireAfterAccess,
        ByteSizeValue maxWeight
    ) {
        if (expireAfterWrite.nanos() > 0) {
            builder.setExpireAfterWrite(expireAfterWrite);
        }
        if (expireAfterAccess.nanos() > 0) {
            builder.setExpireAfterAccess(expireAfterAccess);
        }
        builder.setMaximumWeight(maxWeight.getBytes());
        return builder;
    }

    public Caches(Settings settings) {
        this(LTR_CACHE_EXPIRE_AFTER_WRITE.get(settings), LTR_CACHE_EXPIRE_AFTER_READ.get(settings), LTR_CACHE_MEM_SETTING.get(settings));
    }

    private void onAdd(Object gen, CacheKey k, Object acc) {
        statsLock.readLock().lock();
        try {
            if (gen == generation) {
                perStoreStats.compute(k.getStoreName(), (k2, v) -> v != null ? v.add(acc) : new PerStoreStats(acc));
            }
        } finally {
            statsLock.readLock().unlock();
        }
    }

    private void onRemove(Object gen, CacheKey k, Object acc) {
        statsLock.readLock().lock();
        try {
            if (gen != generation) {
                return;
            }
            perStoreStats.compute(k.getStoreName(), (k2, v) -> {
                assert v != null;
                // return null should remove the entry
                return v.remove(acc) > 0 ? v : null;
            });
        } finally {
            statsLock.readLock().unlock();
        }
    }

    Feature loadFeature(CacheKey key, CheckedFunction<String, Feature, IOException> loader) throws IOException {
        return cacheLoad(key, () -> featureCache, loader);
    }

    FeatureSet loadFeatureSet(CacheKey key, CheckedFunction<String, FeatureSet, IOException> loader) throws IOException {
        return cacheLoad(key, () -> featureSetCache, loader);
    }

    CompiledLtrModel loadModel(CacheKey key, CheckedFunction<String, CompiledLtrModel, IOException> loader) throws IOException {
        return cacheLoad(key, () -> modelCache, loader);
    }

    private <E> E cacheLoad(CacheKey key, Supplier<Cache<CacheKey, E>> cacheRef, CheckedFunction<String, E, IOException> loader)
        throws IOException {
        // The cache and its generation must be read together, or a rebuild in between would pair them wrongly.
        final Cache<CacheKey, E> cache;
        final Object gen;
        statsLock.readLock().lock();
        try {
            cache = cacheRef.get();
            gen = generation;
        } finally {
            statsLock.readLock().unlock();
        }
        try {
            return cache.computeIfAbsent(key, (k) -> {
                E elt = loader.apply(k.getId());
                if (elt != null) {
                    onAdd(gen, k, elt);
                }
                return elt;
            });
        } catch (ExecutionException e) {
            throw new IOException(e.getMessage(), e.getCause());
        }
    }

    public void evict(String index) {
        evict(index, featureCache);
        evict(index, featureSetCache);
        evict(index, modelCache);
    }

    public void evictFeature(String index, String name) {
        featureCache.invalidate(new CacheKey(index, name));
    }

    public void evictFeatureSet(String index, String name) {
        featureSetCache.invalidate(new CacheKey(index, name));
    }

    public void evictModel(String index, String name) {
        modelCache.invalidate(new CacheKey(index, name));
    }

    private void evict(String index, Cache<CacheKey, ?> cache) {
        Iterator<CacheKey> ite = cache.keys().iterator();
        while (ite.hasNext()) {
            if (ite.next().storeName.equals(index)) {
                ite.remove();
            }
        }
    }

    public Cache<CacheKey, Feature> featureCache() {
        return featureCache;
    }

    public Cache<CacheKey, FeatureSet> featureSetCache() {
        return featureSetCache;
    }

    public Cache<CacheKey, CompiledLtrModel> modelCache() {
        return modelCache;
    }

    public Set<String> getCachedStoreNames() {
        return perStoreStats.keySet();
    }

    public Stream<Map.Entry<String, PerStoreStats>> perStoreStatsStream() {
        return perStoreStats.entrySet().stream();
    }

    public PerStoreStats getPerStoreStats(String store) {
        PerStoreStats stats = perStoreStats.get(store);
        if (stats != null) {
            return stats;
        }
        return PerStoreStats.EMPTY;
    }

    public long getMaxWeight() {
        return maxWeight.getBytes();
    }

    public static class CacheKey {
        private final String storeName;
        private final String id;

        public CacheKey(String storeName, String id) {
            this.storeName = Objects.requireNonNull(storeName);
            this.id = Objects.requireNonNull(id);
        }

        public String getStoreName() {
            return storeName;
        }

        public String getId() {
            return id;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o)
                return true;
            if (o == null || getClass() != o.getClass())
                return false;

            CacheKey cacheKey = (CacheKey) o;

            if (!storeName.equals(cacheKey.storeName))
                return false;
            return id.equals(cacheKey.id);
        }

        @Override
        public int hashCode() {
            int result = storeName.hashCode();
            result = 31 * result + id.hashCode();
            return result;
        }
    }

    public static class PerStoreStats {
        public static final PerStoreStats EMPTY = new PerStoreStats();
        private final AtomicLong ramAll = new AtomicLong();
        private final AtomicInteger countAll = new AtomicInteger();

        private final AtomicLong featureRam = new AtomicLong();
        private final AtomicInteger featureCount = new AtomicInteger();
        private final AtomicLong featureSetRam = new AtomicLong();
        private final AtomicInteger featureSetCount = new AtomicInteger();
        private final AtomicLong modelRam = new AtomicLong();
        private final AtomicInteger modelCount = new AtomicInteger();

        PerStoreStats() {}

        PerStoreStats(Object acc) {
            add(Objects.requireNonNull(acc));
        }

        public PerStoreStats add(Object elt) {
            int nb = update(true, elt);
            assert nb > 0;
            return this;
        }

        private long remove(Object elt) {
            return update(false, elt);
        }

        private int update(boolean add, Object elt) {
            Objects.requireNonNull(elt);
            final AtomicInteger count;
            final AtomicLong ram;
            final int factor = add ? 1 : -1;
            if (elt instanceof Feature) {
                count = featureCount;
                ram = featureRam;
            } else if (elt instanceof FeatureSet) {
                count = featureSetCount;
                ram = featureSetRam;
            } else if (elt instanceof CompiledLtrModel) {
                count = modelCount;
                ram = modelRam;
            } else {
                throw new IllegalArgumentException("Unsupported class " + elt.getClass());
            }
            long ramUsed = 1;
            if (elt instanceof Accountable) {
                ramUsed = ((Accountable) elt).ramBytesUsed();
            }

            ram.addAndGet(factor * ramUsed);
            assert ram.get() >= 0;
            count.addAndGet(factor);
            assert count.get() >= 0;

            ramAll.addAndGet(factor * ramUsed);
            assert ramAll.get() >= 0;
            return countAll.addAndGet(factor);
        }

        public long totalRam() {
            return ramAll.get();
        }

        public int totalCount() {
            return countAll.get();
        }

        public long featureRam() {
            return featureRam.get();
        }

        public int featureCount() {
            return featureCount.get();
        }

        public long featureSetRam() {
            return featureSetRam.get();
        }

        public int featureSetCount() {
            return featureSetCount.get();
        }

        public long modelRam() {
            return modelRam.get();
        }

        public int modelCount() {
            return modelCount.get();
        }
    }
}
