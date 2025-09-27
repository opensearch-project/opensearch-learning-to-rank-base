/*
 * SPDX-License-Identifier: Apache-2.0
 *   Copyright 2020 Amazon.com, Inc. or its affiliates. All Rights Reserved.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License").
 *   You may not use this file except in compliance with the License.
 *   A copy of the License is located at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   or in the "license" file accompanying this file. This file is distributed
 *   on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 *   express or implied. See the License for the specific language governing
 *   permissions and limitations under the License.
 */

package org.opensearch.ltr.settings;

import static java.util.Collections.unmodifiableMap;
import static org.opensearch.common.settings.Setting.Property.Dynamic;
import static org.opensearch.common.settings.Setting.Property.NodeScope;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.opensearch.cluster.service.ClusterService;
import org.opensearch.common.settings.Setting;
import org.opensearch.common.settings.Settings;

public class LTRSettings {

    private static Logger logger = LogManager.getLogger(LTRSettings.class);

    /**
     * Singleton instance
     */
    private static LTRSettings INSTANCE;

    /**
     * Settings name
     */
    public static final String LTR_PLUGIN_ENABLED = "ltr.plugin.enabled";
    public static final String LTR_BREAKER_ENABLED = "ltr.breaker.enabled";
    public static final String LTR_LOGGING_USE_GLOBAL_STATS = "ltr.logging.use_global_stats";

    private final Map<String, Setting<?>> settings = unmodifiableMap(new HashMap<String, Setting<?>>() {
        {
            /**
             * LTR plugin enable/disable setting
             */
            put(LTR_PLUGIN_ENABLED, Setting.boolSetting(LTR_PLUGIN_ENABLED, true, NodeScope, Dynamic));

            /**
             * LTR breaker enable/disable setting
             */
            put(LTR_BREAKER_ENABLED, Setting.boolSetting(LTR_BREAKER_ENABLED, true, NodeScope, Dynamic));
            /**
             * Use global collection/term stats for logging (DFS-like priming in fetch)
             */
            put(LTR_LOGGING_USE_GLOBAL_STATS, Setting.boolSetting(LTR_LOGGING_USE_GLOBAL_STATS, true, NodeScope, Dynamic));
        }
    });

    /** Latest setting value for each registered key. Thread-safe is required. */
    private final Map<String, Object> latestSettings = new ConcurrentHashMap<>();

    private ClusterService clusterService;

    private LTRSettings() {}

    public static synchronized LTRSettings getInstance() {
        if (INSTANCE == null) {
            INSTANCE = new LTRSettings();
        }
        return INSTANCE;
    }

    private void setSettingsUpdateConsumers() {
        for (Setting<?> setting : settings.values()) {
            clusterService.getClusterSettings().addSettingsUpdateConsumer(setting, newVal -> {
                logger.info("[LTR] The value of setting [{}] changed to [{}]", setting.getKey(), newVal);
                latestSettings.put(setting.getKey(), newVal);
            });
        }
    }

    /**
     * Get setting value by key. Return default value if not configured explicitly.
     *
     * @param key   setting key.
     * @param <T> Setting type
     * @return T     setting value or default
     */
    @SuppressWarnings("unchecked")
    public <T> T getSettingValue(String key) {
        return (T) latestSettings.getOrDefault(key, getSetting(key).getDefault(Settings.EMPTY));
    }

    private Setting<?> getSetting(String key) {
        if (settings.containsKey(key)) {
            return settings.get(key);
        }
        throw new IllegalArgumentException("Cannot find setting by key [" + key + "]");
    }

    public static boolean isLTRPluginEnabled() {
        return LTRSettings.getInstance().getSettingValue(LTRSettings.LTR_PLUGIN_ENABLED);
    }

    public static boolean isLTRBreakerEnabled() {
        return LTRSettings.getInstance().getSettingValue(LTRSettings.LTR_BREAKER_ENABLED);
    }

    public static boolean isLTRLoggingUseGlobalStats() {
        return LTRSettings.getInstance().getSettingValue(LTR_LOGGING_USE_GLOBAL_STATS);
    }

    public void init(ClusterService clusterService) {
        this.clusterService = clusterService;
        setSettingsUpdateConsumers();
    }

    public List<Setting<?>> getSettings() {
        return new ArrayList<>(settings.values());
    }
}
