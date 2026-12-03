/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright [2016] Doug Turnbull
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package com.o19s.es.ltr.query;

import static org.hamcrest.CoreMatchers.containsString;

import java.util.*;
import java.util.concurrent.ExecutionException;

import org.hamcrest.Matchers;
import org.opensearch.action.search.SearchRequestBuilder;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.action.support.WriteRequest;
import org.opensearch.index.query.QueryBuilder;
import org.opensearch.index.query.QueryBuilders;
import org.opensearch.index.query.WrapperQueryBuilder;
import org.opensearch.search.SearchHit;
import org.opensearch.search.builder.SearchSourceBuilder;
import org.opensearch.search.rescore.QueryRescoreMode;
import org.opensearch.search.rescore.QueryRescorerBuilder;

import com.o19s.es.ltr.LtrTestUtils;
import com.o19s.es.ltr.action.AddFeaturesToSetAction.AddFeaturesToSetRequestBuilder;
import com.o19s.es.ltr.action.BaseIntegrationTest;
import com.o19s.es.ltr.action.CachesStatsAction;
import com.o19s.es.ltr.action.CachesStatsAction.CachesStatsNodesResponse;
import com.o19s.es.ltr.action.ClearCachesAction;
import com.o19s.es.ltr.action.CreateModelFromSetAction.CreateModelFromSetRequestBuilder;
import com.o19s.es.ltr.feature.store.ScriptFeature;
import com.o19s.es.ltr.feature.store.StoredFeature;
import com.o19s.es.ltr.feature.store.StoredFeatureSet;
import com.o19s.es.ltr.feature.store.StoredLtrModel;
import com.o19s.es.ltr.feature.store.index.IndexFeatureStore;
import com.o19s.es.ltr.logging.LoggingSearchExtBuilder;

/**
 * Created by doug on 12/29/16.
 */
public class StoredLtrQueryIT extends BaseIntegrationTest {

    private static final String SIMPLE_MODEL = "{"
        + "\"feature1\": 1,"
        + "\"feature2\": -1,"
        + "\"feature3\": 10,"
        + "\"feature4\": 1,"
        + "\"feature5\": 1,"
        + "\"feature6\": 1"
        + "}";

    private static final String SIMPLE_SCRIPT_MODEL = "{" + "\"feature1\": 1," + "\"feature6\": 1" + "}";

    public void testScriptFeatureUseCase() throws Exception {
        addElement(
            new StoredFeature(
                "feature1",
                Collections.singletonList("query"),
                "mustache",
                QueryBuilders.matchQuery("field1", "{{query}}").toString()
            )
        );
        addElement(
            new StoredFeature(
                "feature6",
                Arrays.asList("query", "extra_multiplier_ltr"),
                ScriptFeature.TEMPLATE_LANGUAGE,
                "{\"lang\": \"native\", \"source\": \"feature_extractor\", \"params\": { \"dependent_feature\": \"feature1\","
                    + " \"extra_script_params\" : {\"extra_multiplier_ltr\": \"extra_multiplier\"}}}"
            )
        );
        AddFeaturesToSetRequestBuilder builder = new AddFeaturesToSetRequestBuilder(client());

        builder.request().setFeatureSet("my_set");
        builder.request().setFeatureNameQuery("feature1");
        builder.request().setStore(IndexFeatureStore.DEFAULT_STORE);
        builder.execute().get();
        builder.request().setFeatureNameQuery("feature6");
        long version = builder.get().getResponse().getVersion();

        CreateModelFromSetRequestBuilder createModelFromSetRequestBuilder = new CreateModelFromSetRequestBuilder(client());
        createModelFromSetRequestBuilder
            .withVersion(
                IndexFeatureStore.DEFAULT_STORE,
                "my_set",
                version,
                "my_model",
                new StoredLtrModel.LtrModelDefinition("model/linear", SIMPLE_SCRIPT_MODEL, true)
            );
        createModelFromSetRequestBuilder.get();
        buildIndex();
        Map<String, Object> params = new HashMap<>();
        params.put("query", "hello");
        params.put("dependent_feature", new HashMap<>());
        params.put("extra_multiplier_ltr", 100.0d);
        SearchRequestBuilder sb = client()
            .prepareSearch("test_index")
            .setQuery(QueryBuilders.matchQuery("field1", "world"))
            .setRescorer(
                new QueryRescorerBuilder(
                    new WrapperQueryBuilder(
                        new StoredLtrQueryBuilder(LtrTestUtils.nullLoader()).modelName("my_model").params(params).toString()
                    )
                ).setScoreMode(QueryRescoreMode.Total).setQueryWeight(0).setRescoreQueryWeight(1)
            );

        SearchResponse sr = sb.get();
        assertEquals(1, sr.getHits().getTotalHits().value());
        float feature1 = baseScore("field1", "hello");
        // feature1 * 1 + feature6 (= feature1 * extra_multiplier) * 1
        assertScore(feature1 + 100 * feature1, sr);
    }

    public void testFullUsecase() throws Exception {
        addElement(
            new StoredFeature(
                "feature1",
                Collections.singletonList("query"),
                "mustache",
                QueryBuilders.matchQuery("field1", "{{query}}").toString()
            )
        );
        addElement(
            new StoredFeature(
                "feature2",
                Collections.singletonList("query"),
                "mustache",
                QueryBuilders.matchQuery("field2", "{{query}}").toString()
            )
        );
        addElement(
            new StoredFeature("feature3", Collections.singletonList("query"), "derived_expression", "(feature1 - feature2) > 0 ? 1 : -1")
        );
        addElement(
            new StoredFeature(
                "feature4",
                Collections.singletonList("query"),
                "mustache",
                QueryBuilders.matchQuery("field1", "{{query}}").toString()
            )
        );
        addElement(
            new StoredFeature(
                "feature5",
                Collections.singletonList("multiplier"),
                "derived_expression",
                "(feature1 - feature2) > 0 ? feature1 * multiplier:  feature2 * multiplier"
            )
        );
        addElement(
            new StoredFeature(
                "feature6",
                Collections.singletonList("query"),
                ScriptFeature.TEMPLATE_LANGUAGE,
                "{\"lang\": \"native\", \"source\": \"feature_extractor\", \"params\": { \"dependent_feature\": \"feature1\"}}"
            )
        );

        AddFeaturesToSetRequestBuilder builder = new AddFeaturesToSetRequestBuilder(client());
        builder.request().setFeatureSet("my_set");
        builder.request().setFeatureNameQuery("feature1");
        builder.request().setStore(IndexFeatureStore.DEFAULT_STORE);
        builder.execute().get();

        builder.request().setFeatureNameQuery("feature2");
        builder.execute().get();

        builder.request().setFeatureNameQuery("feature3");
        builder.execute().get();

        builder.request().setFeatureNameQuery("feature4");
        builder.execute().get();

        builder.request().setFeatureNameQuery("feature5");
        builder.execute().get();

        builder.request().setFeatureNameQuery("feature6");
        long version = builder.get().getResponse().getVersion();

        CreateModelFromSetRequestBuilder createModelFromSetRequestBuilder = new CreateModelFromSetRequestBuilder(client());
        createModelFromSetRequestBuilder
            .withVersion(
                IndexFeatureStore.DEFAULT_STORE,
                "my_set",
                version,
                "my_model",
                new StoredLtrModel.LtrModelDefinition("model/linear", SIMPLE_MODEL, true)
            );
        createModelFromSetRequestBuilder.get();
        buildIndex();
        Map<String, Object> params = new HashMap<>();

        boolean negativeScore = false;
        params.put("query", negativeScore ? "bonjour" : "hello");
        params.put("multiplier", negativeScore ? Integer.parseInt("-1") : 1.0);
        params.put("dependent_feature", new HashMap<>());
        SearchRequestBuilder sb = client()
            .prepareSearch("test_index")
            .setQuery(QueryBuilders.matchQuery("field1", "world"))
            .setRescorer(
                new QueryRescorerBuilder(
                    new WrapperQueryBuilder(
                        new StoredLtrQueryBuilder(LtrTestUtils.nullLoader()).modelName("my_model").params(params).toString()
                    )
                ).setScoreMode(QueryRescoreMode.Total).setQueryWeight(0).setRescoreQueryWeight(1)
            );

        SearchResponse sr = sb.get();
        assertEquals(1, sr.getHits().getTotalHits().value());
        float feature1 = baseScore("field1", "hello");
        // query "hello": feature2 = 0, feature3 = 1, feature4 = feature5 = feature1, feature6 = feature1 * 10
        // feature1 - feature2 + 10 * feature3 + feature4 + feature5 + feature6
        assertScore(feature1 + 10 + feature1 + feature1 + 10 * feature1, sr);

        negativeScore = true;
        params.put("query", negativeScore ? "bonjour" : "hello");
        params.put("multiplier", negativeScore ? -1 : 1.0);
        params.put("dependent_feature", new HashMap<>());
        sb = client()
            .prepareSearch("test_index")
            .setQuery(QueryBuilders.matchQuery("field1", "world"))
            .setRescorer(
                new QueryRescorerBuilder(
                    new WrapperQueryBuilder(
                        new StoredLtrQueryBuilder(LtrTestUtils.nullLoader()).modelName("my_model").params(params).toString()
                    )
                ).setScoreMode(QueryRescoreMode.Total).setQueryWeight(0).setRescoreQueryWeight(1)
            );

        sr = sb.get();
        assertEquals(1, sr.getHits().getTotalHits().value());
        float feature2 = baseScore("field2", "bonjour");
        // query "bonjour": feature1 = feature4 = feature6 = 0, feature3 = -1, feature5 = feature2 * -1
        // feature1 - feature2 + 10 * feature3 + feature4 + feature5 + feature6
        assertScore(-feature2 - 10 - feature2, sr);

        // Test profiling
        sb = client()
            .prepareSearch("test_index")
            .setProfile(true)
            .setQuery(QueryBuilders.matchQuery("field1", "world"))
            .setRescorer(
                new QueryRescorerBuilder(
                    new WrapperQueryBuilder(
                        new StoredLtrQueryBuilder(LtrTestUtils.nullLoader()).modelName("my_model").params(params).toString()
                    )
                ).setScoreMode(QueryRescoreMode.Total).setQueryWeight(0).setRescoreQueryWeight(1)
            );

        sr = sb.get();
        assertThat(sr.getProfileResults().isEmpty(), Matchers.equalTo(false));
        // we use only feature4 score and ignore other scores
        params.put("query", "hello");
        sb = client()
            .prepareSearch("test_index")
            .setQuery(QueryBuilders.matchQuery("field1", "world"))
            .setRescorer(
                new QueryRescorerBuilder(
                    new WrapperQueryBuilder(
                        new StoredLtrQueryBuilder(LtrTestUtils.nullLoader())
                            .modelName("my_model")
                            .params(params)
                            .activeFeatures(Collections.singletonList("feature4"))
                            .toString()
                    )
                ).setScoreMode(QueryRescoreMode.Total).setQueryWeight(0).setRescoreQueryWeight(1)
            );

        sr = sb.get();
        assertEquals(1, sr.getHits().getTotalHits().value());
        assertScore(feature1, sr);

        // we use feature 5 with query time positive int multiplier passed to feature5
        params.put("query", "hello");
        params.put("multiplier", Integer.parseInt("100"));
        sb = client()
            .prepareSearch("test_index")
            .setQuery(QueryBuilders.matchQuery("field1", "world"))
            .setRescorer(
                new QueryRescorerBuilder(
                    new WrapperQueryBuilder(
                        new StoredLtrQueryBuilder(LtrTestUtils.nullLoader())
                            .modelName("my_model")
                            .params(params)
                            .activeFeatures(Arrays.asList("feature1", "feature2", "feature5"))
                            .toString()
                    )
                ).setScoreMode(QueryRescoreMode.Total).setQueryWeight(0).setRescoreQueryWeight(1)
            );
        sr = sb.get();
        assertEquals(1, sr.getHits().getTotalHits().value());
        // feature1 - feature2 (= 0) + feature5 (= feature1 * 100)
        assertScore(feature1 + 100 * feature1, sr);

        // we use feature 5 with query time negative double multiplier passed to feature5
        params.put("query", "hello");
        params.put("multiplier", Double.parseDouble("-100.55"));
        sb = client()
            .prepareSearch("test_index")
            .setQuery(QueryBuilders.matchQuery("field1", "world"))
            .setRescorer(
                new QueryRescorerBuilder(
                    new WrapperQueryBuilder(
                        new StoredLtrQueryBuilder(LtrTestUtils.nullLoader())
                            .modelName("my_model")
                            .params(params)
                            .activeFeatures(Arrays.asList("feature1", "feature2", "feature5"))
                            .toString()
                    )
                ).setScoreMode(QueryRescoreMode.Total).setQueryWeight(0).setRescoreQueryWeight(1)
            );
        sr = sb.get();
        assertEquals(1, sr.getHits().getTotalHits().value());
        // feature1 - feature2 (= 0) + feature5 (= feature1 * -100.55)
        assertScore(feature1 - 100.55f * feature1, sr);

        // we use feature1 and feature6(ScriptFeature)
        params.put("query", "hello");
        params.put("dependent_feature", new HashMap<>());
        sb = client()
            .prepareSearch("test_index")
            .setQuery(QueryBuilders.matchQuery("field1", "world"))
            .setRescorer(
                new QueryRescorerBuilder(
                    new WrapperQueryBuilder(
                        new StoredLtrQueryBuilder(LtrTestUtils.nullLoader())
                            .modelName("my_model")
                            .params(params)
                            .activeFeatures(Arrays.asList("feature1", "feature6"))
                            .toString()
                    )
                ).setScoreMode(QueryRescoreMode.Total).setQueryWeight(0).setRescoreQueryWeight(1)
            );
        sr = sb.get();
        assertEquals(1, sr.getHits().getTotalHits().value());
        // feature1 + feature6 (= feature1 * 10)
        assertScore(feature1 + 10 * feature1, sr);

        StoredLtrModel model = getElement(StoredLtrModel.class, StoredLtrModel.TYPE, "my_model");
        CachesStatsNodesResponse stats = client()
            .execute(CachesStatsAction.INSTANCE, new CachesStatsAction.CachesStatsNodesRequest())
            .get();
        assertEquals(1, stats.getAll().getTotal().getCount());
        assertEquals(model.compile(parserFactory()).ramBytesUsed(), stats.getAll().getTotal().getRam());
        assertEquals(1, stats.getAll().getModels().getCount());
        assertEquals(model.compile(parserFactory()).ramBytesUsed(), stats.getAll().getModels().getRam());
        assertEquals(0, stats.getAll().getFeatures().getCount());
        assertEquals(0, stats.getAll().getFeatures().getRam());
        assertEquals(0, stats.getAll().getFeaturesets().getCount());
        assertEquals(0, stats.getAll().getFeaturesets().getRam());

        ClearCachesAction.ClearCachesNodesRequest clearCache = new ClearCachesAction.ClearCachesNodesRequest();
        clearCache.clearModel(IndexFeatureStore.DEFAULT_STORE, "my_model");
        client().execute(ClearCachesAction.INSTANCE, clearCache).get();

        stats = client().execute(CachesStatsAction.INSTANCE, new CachesStatsAction.CachesStatsNodesRequest()).get();
        assertEquals(0, stats.getAll().getTotal().getCount());
        assertEquals(0, stats.getAll().getTotal().getRam());

    }

    public void testInvalidDerived() throws Exception {
        addElement(new StoredFeature("bad_df", Collections.singletonList("query"), "derived_expression", "what + is + this"));

        AddFeaturesToSetRequestBuilder builder = new AddFeaturesToSetRequestBuilder(client());
        builder.request().setFeatureSet("my_bad_set");
        builder.request().setFeatureNameQuery("bad_df");
        builder.request().setStore(IndexFeatureStore.DEFAULT_STORE);

        assertThat(
            expectThrows(ExecutionException.class, () -> builder.execute().get()).getMessage(),
            containsString("refers to unknown feature")
        );
    }

    /**
     * Score of a plain match query on the single test document. Used as the baseline for the feature values,
     * so that the assertions don't depend on the exact similarity implementation (e.g. LUCENE-8563).
     */
    private float baseScore(String field, String text) {
        SearchResponse sr = client().prepareSearch("test_index").setQuery(QueryBuilders.matchQuery(field, text)).get();
        assertEquals(1, sr.getHits().getTotalHits().value());
        float score = sr.getHits().getAt(0).getScore();
        assertThat(score, Matchers.greaterThan(0.0f));
        return score;
    }

    private static void assertScore(float expected, SearchResponse sr) {
        assertEquals(expected, sr.getHits().getAt(0).getScore(), Math.max(1e-5f, Math.abs(expected) * 1e-5f));
    }

    public void buildIndex() {
        client().admin().indices().prepareCreate("test_index").get();
        client()
            .prepareIndex("test_index")
            .setRefreshPolicy(WriteRequest.RefreshPolicy.IMMEDIATE)
            .setSource("field1", "hello world", "field2", "bonjour world")
            .get();
    }

    private static final String SIMPLE_MODEL_XGB = "[{"
        + "\"nodeid\": 0,"
        + "\"split\":\"text_feature1\","
        + "\"depth\":0,"
        + "\"split_condition\":100.0,"
        + "\"yes\":1,"
        + "\"no\":2,"
        + "\"missing\":2,"
        + "\"children\": ["
        + "   {\"nodeid\": 1, \"depth\": 1, \"leaf\": 0.5},"
        + "   {\"nodeid\": 2, \"depth\": 1, \"leaf\": 0.2}"
        + "]}]";

    private static final String SIMPLE_MODEL_XGB_MISSING_YES = "[{"
        + "\"nodeid\": 0,"
        + "\"split\":\"text_feature1\","
        + "\"depth\":0,"
        + "\"split_condition\":100.0,"
        + "\"yes\":1,"
        + "\"no\":2,"
        + "\"missing\":1,"
        + "\"children\": ["
        + "   {\"nodeid\": 1, \"depth\": 1, \"leaf\": 0.5},"
        + "   {\"nodeid\": 2, \"depth\": 1, \"leaf\": 0.2}"
        + "]}]";

    // Object form with missing_as_zero=true; same "missing":2 as SIMPLE_MODEL_XGB (which scores 0.2),
    // but a missing feature is treated as 0.0 (100 > 0 -> "yes") so it scores 0.5.
    private static final String SIMPLE_MODEL_XGB_MISSING_AS_ZERO = "{"
        + "\"missing_as_zero\": true,"
        + "\"objective\": \"reg:linear\","
        + "\"splits\": [{"
        + "\"nodeid\": 0,"
        + "\"split\":\"text_feature1\","
        + "\"depth\":0,"
        + "\"split_condition\":100.0,"
        + "\"yes\":1,"
        + "\"no\":2,"
        + "\"missing\":2,"
        + "\"children\": ["
        + "   {\"nodeid\": 1, \"depth\": 1, \"leaf\": 0.5},"
        + "   {\"nodeid\": 2, \"depth\": 1, \"leaf\": 0.2}"
        + "]}]}";

    public void testScriptFeatureUseCaseMissingFeatureNaiveAdditiveDecisionTree() throws Exception {
        assertMissingFeatureScore(SIMPLE_MODEL_XGB, 0.2F);
    }

    public void testScriptFeatureUseCaseMissingFeatureRoutedByMissingDirection() throws Exception {
        // "missing":1 -> a missing feature must take the "yes" child (leaf 0.5), not the "no" child.
        assertMissingFeatureScore(SIMPLE_MODEL_XGB_MISSING_YES, 0.5F);
    }

    public void testMissingAsZeroModelScoresExplainsAndLogsZero() throws Exception {
        // Model missing_as_zero=true: a missing feature is 0.0 -> routes "yes" (0.5), explain reports 0.00,
        // and (with the log spec's missing_as_zero) _ltrlog records 0.0 for the missing feature.
        StoredFeatureSet set = new StoredFeatureSet(
            "my_set",
            Collections
                .singletonList(
                    new StoredFeature(
                        "text_feature1",
                        Collections.singletonList("query"),
                        "mustache",
                        QueryBuilders.matchQuery("field1", "{{query}}").toString()
                    )
                )
        );
        addElement(set);
        addElement(
            new StoredLtrModel(
                "my_model",
                set,
                new StoredLtrModel.LtrModelDefinition("model/xgboost+json", SIMPLE_MODEL_XGB_MISSING_AS_ZERO, true)
            )
        );
        buildIndex();

        Map<String, Object> params = new HashMap<>();
        params.put("query", "bonjour");
        StoredLtrQueryBuilder sbuilder = new StoredLtrQueryBuilder(LtrTestUtils.nullLoader())
            .featureSetName("my_set")
            .modelName("my_model")
            .params(params)
            .queryName("test")
            .boost(1);
        QueryBuilder query = QueryBuilders.boolQuery().must(new WrapperQueryBuilder(sbuilder.toString()));
        SearchSourceBuilder sourceBuilder = new SearchSourceBuilder()
            .query(query)
            .explain(true)
            .fetchSource(true)
            .size(10)
            .ext(Collections.singletonList(new LoggingSearchExtBuilder().addQueryLogging("log", "test", true)));

        SearchResponse resp = client().prepareSearch("test_index").setSource(sourceBuilder).get();
        SearchHit hit = resp.getHits().getAt(0);

        // score: missing -> 0.0 -> "yes" -> 0.5
        assertEquals(0.5F, hit.getScore(), Math.ulp(0.5F));
        // explain: default value reported as 0.00 (not NaN), consistent with scoring
        String explanation = hit.getExplanation().getDetails()[0].getDescription();
        assertThat(explanation, containsString("default value of 0.00 used"));
        // _ltrlog: missing feature logged as 0.0
        Map<String, List<Map<String, Object>>> logs = hit.getFields().get("_ltrlog").getValue();
        List<Map<String, Object>> log = logs.get("log");
        assertEquals("text_feature1", log.get(0).get("name"));
        assertEquals(0.0F, ((Number) log.get(0).get("value")).floatValue(), Math.ulp(0.0F));
    }

    private void assertMissingFeatureScore(String xgbModel, float expectedScore) throws Exception {
        List<StoredFeature> features = new ArrayList<>(1);
        features
            .add(
                new StoredFeature(
                    "text_feature1",
                    Collections.singletonList("query"),
                    "mustache",
                    QueryBuilders.matchQuery("field1", "{{query}}").toString()
                )
            );

        StoredFeatureSet set = new StoredFeatureSet("my_set", features);
        addElement(set);
        StoredLtrModel model = new StoredLtrModel(
            "my_model",
            set,
            new StoredLtrModel.LtrModelDefinition("model/xgboost+json", xgbModel, true)
        );
        addElement(model);

        buildIndex();

        Map<String, Object> params = new HashMap<>();
        params.put("query", "bonjour");
        StoredLtrQueryBuilder sbuilder = new StoredLtrQueryBuilder(LtrTestUtils.nullLoader())
            .featureSetName("my_set")
            .modelName("my_model")
            .params(params)
            .queryName("test")
            .boost(1);

        QueryBuilder query = QueryBuilders.boolQuery().must(new WrapperQueryBuilder(sbuilder.toString()));
        SearchSourceBuilder sourceBuilder = new SearchSourceBuilder()
            .query(query)
            .explain(true)
            .fetchSource(true)
            .size(10)
            .ext(Collections.singletonList(new LoggingSearchExtBuilder().addQueryLogging("log", "test", false)));

        SearchResponse resp = client().prepareSearch("test_index").setSource(sourceBuilder).get();
        SearchHit hit = resp.getHits().getAt(0);
        assertTrue(hit.getFields().containsKey("_ltrlog"));
        Map<String, List<Map<String, Object>>> logs = hit.getFields().get("_ltrlog").getValue();
        assertTrue(logs.containsKey("log"));
        List<Map<String, Object>> log = logs.get("log");

        // verify that text_feature1 has a missing value, and that the reported score results from the model taking the
        // corresponding branch, along with the explanation
        String explanation = hit.getExplanation().getDetails()[0].getDescription();
        assertThat(explanation, containsString("default value of NaN used"));

        assertEquals("text_feature1", log.get(0).get("name"));
        assertEquals(null, log.get(0).get("value"));

        assertEquals(expectedScore, hit.getScore(), Math.ulp(expectedScore));
    }

}
