/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.o19s.es.ltr.logging;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.opensearch.client.Request;
import org.opensearch.client.Response;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.xcontent.XContentFactory;
import org.opensearch.common.xcontent.support.XContentMapValues;
import org.opensearch.test.rest.OpenSearchRestTestCase;

/**
 * Feature logging under {@code dfs_query_then_fetch} on a real multi-node cluster, driven over REST.
 *
 * <p>The index has two shards that live on different nodes and an asymmetric document frequency for one term, so shard-local
 * statistics give a different answer on each shard. The query phase and the fetch phase reach each shard through the transport
 * layer, and the coordinating node is a different one from run to run. The logged value has to be the same on both shards and has to
 * be computed from the global statistics.
 *
 * <p>Runs only in the {@code integTestMultiNode} task, which starts a cluster with several nodes.
 */
public class LoggingDfsMultiNodeIT extends OpenSearchRestTestCase {

    private static final String INDEX = "dfs_multi_node";
    private static final String FIELD = "field1";
    private static final String TERM = "rare";
    private static final String LOGGER = "first_log";
    private static final String SCRIPT_SET = "df_set";
    private static final String SCRIPT_FEATURE = "df_feature";
    private static final String MATCH_SET = "match_set";
    private static final String MATCH_FEATURE = "match_feature";
    /** Documents with TERM on the shard that holds the first routing value, and on the other shard. */
    private static final int DOCS_WITH_TERM_ON_SHARD_A = 1;
    private static final int DOCS_WITH_TERM_ON_SHARD_B = 5;
    /** More than the number of nodes, so that every node coordinates at least one search. */
    private static final int REPEATS = 6;

    /** The id of one document with TERM on each of the two shards. */
    private String idOnShardA;
    private String idOnShardB;

    @Before
    public void setUpIndex() throws Exception {
        Map<String, Object> nodes = entityAsMap(client().performRequest(new Request("GET", "/_nodes")));
        int nodeCount = ((Map<?, ?>) nodes.get("nodes")).size();
        assertTrue("this test needs a cluster with several nodes, found " + nodeCount, nodeCount >= 2);

        client().performRequest(new Request("PUT", "/_ltr"));
        putFeatureSet(
            SCRIPT_SET,
            SCRIPT_FEATURE,
            "script_feature",
            Map
                .of(
                    "lang",
                    "painless",
                    "source",
                    "def df = params.termStats.get().get('df'); return df.size() > 0 ? df.get(0) : 0.0;",
                    "params",
                    Map.of("term_stat", Map.of("analyzer", "!standard", "terms", List.of(TERM), "fields", List.of(FIELD)))
                )
        );
        putFeatureSet(MATCH_SET, MATCH_FEATURE, "mustache", Map.of("match", Map.of(FIELD, "{{query}}")));

        // One shard per node at most, so the two shards are on two different nodes.
        createIndex(
            INDEX,
            Settings
                .builder()
                .put("index.number_of_shards", 2)
                .put("index.number_of_replicas", 0)
                .put("index.routing.allocation.total_shards_per_node", 1)
                .build(),
            "\"properties\": {\"" + FIELD + "\": {\"type\": \"text\"}}"
        );
        ensureGreen(INDEX);

        String shardA = shardOf("r0");
        String shardB = shardOf("r1");
        assertNotEquals("routing values r0 and r1 must reach different shards", shardA, shardB);
        assertNotEquals("the two shards must be on different nodes", nodeOf("r0"), nodeOf("r1"));

        idOnShardA = indexDoc("r0", TERM + " common");
        indexDoc("r0", "common only");
        for (int i = 1; i < DOCS_WITH_TERM_ON_SHARD_A; i++) {
            indexDoc("r0", TERM + " filler");
        }
        idOnShardB = indexDoc("r1", TERM + " common");
        for (int i = 1; i < DOCS_WITH_TERM_ON_SHARD_B; i++) {
            indexDoc("r1", TERM + " filler");
        }
        client().performRequest(new Request("POST", "/" + INDEX + "/_refresh"));
    }

    @After
    public void deleteStore() throws IOException {
        // Delete the store through LTR's API: the base class wipe does not handle system index warnings well.
        Request request = new Request("DELETE", "/_ltr");
        request.addParameter("ignore", "404");
        client().performRequest(request);
    }

    /** df is the document frequency over both shards, not the one of the shard that holds the hit. */
    public void testScriptFeature_namedQueryLogging_usesGlobalDf() throws IOException {
        float globalDf = DOCS_WITH_TERM_ON_SHARD_A + DOCS_WITH_TERM_ON_SHARD_B;
        for (int i = 0; i < REPEATS; i++) {
            assertEquals("shard A, run " + i, globalDf, loggedValue(SCRIPT_SET, SCRIPT_FEATURE, idOnShardA, false), 0.0f);
            assertEquals("shard B, run " + i, globalDf, loggedValue(SCRIPT_SET, SCRIPT_FEATURE, idOnShardB, false), 0.0f);
        }
    }

    public void testScriptFeature_rescoreOnlyLogging_usesGlobalDf() throws IOException {
        float globalDf = DOCS_WITH_TERM_ON_SHARD_A + DOCS_WITH_TERM_ON_SHARD_B;
        for (int i = 0; i < REPEATS; i++) {
            assertEquals("shard A, run " + i, globalDf, loggedValue(SCRIPT_SET, SCRIPT_FEATURE, idOnShardA, true), 0.0f);
            assertEquals("shard B, run " + i, globalDf, loggedValue(SCRIPT_SET, SCRIPT_FEATURE, idOnShardB, true), 0.0f);
        }
    }

    /** The two documents are identical, so global statistics give the same BM25 score on both shards. */
    public void testMatchFeature_namedQueryLogging_isSameOnBothShards() throws IOException {
        float expected = loggedValue(MATCH_SET, MATCH_FEATURE, idOnShardA, false);
        assertTrue("the match feature should have scored, got " + expected, expected > 0f);
        for (int i = 0; i < REPEATS; i++) {
            assertEquals("shard A, run " + i, expected, loggedValue(MATCH_SET, MATCH_FEATURE, idOnShardA, false), 0.0f);
            assertEquals("shard B, run " + i, expected, loggedValue(MATCH_SET, MATCH_FEATURE, idOnShardB, false), 0.0f);
        }
    }

    public void testMatchFeature_rescoreOnlyLogging_isSameOnBothShards() throws IOException {
        float expected = loggedValue(MATCH_SET, MATCH_FEATURE, idOnShardA, true);
        assertTrue("the match feature should have scored, got " + expected, expected > 0f);
        for (int i = 0; i < REPEATS; i++) {
            assertEquals("shard A, run " + i, expected, loggedValue(MATCH_SET, MATCH_FEATURE, idOnShardA, true), 0.0f);
            assertEquals("shard B, run " + i, expected, loggedValue(MATCH_SET, MATCH_FEATURE, idOnShardB, true), 0.0f);
        }
    }

    private void putFeatureSet(String set, String feature, String templateLanguage, Object template) throws IOException {
        Map<String, Object> body = Map
            .of(
                "featureset",
                Map
                    .of(
                        "features",
                        List
                            .of(
                                Map
                                    .of(
                                        "name",
                                        feature,
                                        "params",
                                        List.of("query"),
                                        "template_language",
                                        templateLanguage,
                                        "template",
                                        template
                                    )
                            )
                    )
            );
        Request request = new Request("POST", "/_ltr/_featureset/" + set);
        request.setJsonEntity(XContentFactory.jsonBuilder().map(body).toString());
        client().performRequest(request);
    }

    private String indexDoc(String routing, String text) throws IOException {
        Request request = new Request("POST", "/" + INDEX + "/_doc");
        request.addParameter("routing", routing);
        request.setJsonEntity(XContentFactory.jsonBuilder().startObject().field(FIELD, text).endObject().toString());
        Map<String, Object> response = entityAsMap(client().performRequest(request));
        return (String) response.get("_id");
    }

    private String shardOf(String routing) throws IOException {
        return String.valueOf(firstShardCopy(routing).get("shard"));
    }

    private String nodeOf(String routing) throws IOException {
        return String.valueOf(firstShardCopy(routing).get("node"));
    }

    /** The first copy of the first shard group that a search with this routing value goes to. */
    private Map<?, ?> firstShardCopy(String routing) throws IOException {
        List<?> groups = (List<?>) searchShards(routing).get("shards");
        assertEquals("routing " + routing + " should reach one shard", 1, groups.size());
        return (Map<?, ?>) ((List<?>) groups.get(0)).get(0);
    }

    private Map<String, Object> searchShards(String routing) throws IOException {
        Request request = new Request("GET", "/" + INDEX + "/_search_shards");
        request.addParameter("routing", routing);
        return entityAsMap(client().performRequest(request));
    }

    /**
     * Searches for one document with dfs_query_then_fetch, logging the feature either through a named sltr query or through a
     * rescore, and returns the logged value.
     */
    private float loggedValue(String set, String feature, String id, boolean rescoreOnly) throws IOException {
        Map<String, Object> sltr = Map.of("featureset", set, "params", Map.of("query", TERM), "_name", "test");
        Map<String, Object> ids = Map.of("ids", Map.of("values", List.of(id)));
        Map<String, Object> body = new HashMap<>();
        if (rescoreOnly) {
            body.put("query", ids);
            body.put("rescore", Map.of("window_size", 10, "query", Map.of("rescore_query", Map.of("sltr", sltr))));
            body
                .put(
                    "ext",
                    Map.of("ltr_log", Map.of("log_specs", List.of(Map.of("name", LOGGER, "rescore_index", 0, "missing_as_zero", true))))
                );
        } else {
            body.put("query", Map.of("bool", Map.of("must", List.of(Map.of("sltr", sltr)), "filter", List.of(ids))));
            body.put("ext", Map.of("ltr_log", Map.of("log_specs", List.of(Map.of("name", LOGGER, "named_query", "test")))));
        }
        Request request = new Request("POST", "/" + INDEX + "/_search");
        request.addParameter("search_type", "dfs_query_then_fetch");
        request.addParameter("_source", "false");
        request.setJsonEntity(XContentFactory.jsonBuilder().map(body).toString());
        Response response = client().performRequest(request);

        Map<String, Object> responseMap = entityAsMap(response);
        assertEquals(
            "shard failures: " + XContentMapValues.extractValue("_shards.failures", responseMap),
            0,
            XContentMapValues.extractValue("_shards.failed", responseMap)
        );
        List<?> hits = (List<?>) XContentMapValues.extractValue("hits.hits", responseMap);
        assertEquals("one hit expected for id " + id, 1, hits.size());
        Object ltrLog = XContentMapValues.extractValue("fields._ltrlog", (Map<?, ?>) hits.get(0));
        assertNotNull("no features logged for " + id, ltrLog);
        // fields._ltrlog is a list holding one map from logger name to the list of logged features
        Map<?, ?> byLogger = (Map<?, ?>) ((List<?>) ltrLog).get(0);
        List<?> entries = (List<?>) byLogger.get(LOGGER);
        assertNotNull("logger " + LOGGER + " missing in " + byLogger, entries);
        for (Object entry : entries) {
            Map<?, ?> e = (Map<?, ?>) entry;
            if (feature.equals(e.get("name"))) {
                return ((Number) e.get("value")).floatValue();
            }
        }
        fail("feature " + feature + " not found in " + entries);
        return Float.NaN;
    }
}
