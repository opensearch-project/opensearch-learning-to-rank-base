/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */

package com.o19s.es.ltr;

import org.opensearch.common.settings.Settings;

import com.o19s.es.ltr.NodeSettingsIT.DummyModel;
import com.o19s.es.ltr.action.BaseIntegrationTest;
import com.o19s.es.ltr.feature.store.MemStore;
import com.o19s.es.ltr.feature.store.index.CachedFeatureStore;
import com.o19s.es.ltr.feature.store.index.Caches;

/**
 * Checks that the plugin registers the update consumers for the cache expiry settings, so a
 * {@code PUT _cluster/settings} reaches the node's {@link Caches}. Uses the default (1h) expiry, so entries can
 * only disappear because of the settings update, not because they expired.
 */
public class DynamicCacheSettingsIT extends BaseIntegrationTest {

    public void testUpdatingExpireAfterWriteRebuildsCaches() throws Exception {
        assertUpdateRebuildsCaches(Caches.LTR_CACHE_EXPIRE_AFTER_WRITE.getKey());
    }

    public void testUpdatingExpireAfterReadRebuildsCaches() throws Exception {
        assertUpdateRebuildsCaches(Caches.LTR_CACHE_EXPIRE_AFTER_READ.getKey());
    }

    private void assertUpdateRebuildsCaches(String setting) throws Exception {
        Caches caches = getInstanceFromNode(Caches.class);
        MemStore memStore = new MemStore();
        memStore.add(new DummyModel("model", 250));
        new CachedFeatureStore(memStore, caches).loadModel("model");
        assertEquals(1, caches.modelCache().count());

        try {
            client().admin().cluster().prepareUpdateSettings().setPersistentSettings(Settings.builder().put(setting, "5m")).get();
            assertEquals(0, caches.modelCache().count());
        } finally {
            client().admin().cluster().prepareUpdateSettings().setPersistentSettings(Settings.builder().putNull(setting)).get();
        }
    }
}
