/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.o19s.es.ltr.query;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.opensearch.client.Request;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.xcontent.XContentFactory;
import org.opensearch.common.xcontent.support.XContentMapValues;
import org.opensearch.protobufs.ObjectMap;
import org.opensearch.protobufs.QueryContainer;
import org.opensearch.protobufs.SearchRequest;
import org.opensearch.protobufs.SearchRequestBody;
import org.opensearch.protobufs.SearchResponse;
import org.opensearch.protobufs.StoredLtrQuery;
import org.opensearch.protobufs.services.SearchServiceGrpc;
import org.opensearch.test.rest.OpenSearchRestTestCase;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.StatusRuntimeException;

/**
 * Checks that {@code sltr} queries work over the gRPC transport.
 *
 * <p>Each test builds a store, a feature set and a model through the REST API, then runs the same search over REST and
 * over gRPC and checks that both return the same documents with the same scores. That covers the whole path: the
 * transport-grpc module dispatching the protobuf query to {@link StoredLtrQueryBuilderProtoConverter}, and the
 * resulting query running against the feature store.
 *
 * <p>There is no rescore test: as of OpenSearch 3.10 the transport-grpc module rejects rescore requests with
 * "rescore is not supported yet", so {@code sltr} can only be used as the main query over gRPC.
 *
 * <p>Run it with the integTestGrpc task, which starts a cluster with the gRPC transport enabled.
 */
public class StoredLtrQueryGrpcIT extends OpenSearchRestTestCase {

    private static final String GRPC_PORT = "tests.grpc.port";
    private static final String DATA_INDEX = "ltr-grpc-data";
    private static final String FEATURE_SET = "my_features";
    private static final String MODEL = "my_model";
    private static final String KEYWORDS = "fox";
    private static final float SCORE_DELTA = 1e-4f;

    /** Documents as id, title, body. */
    private static final String[][] DOCUMENTS = {
        { "d1", "quick brown fox", "the fox jumps over the lazy dog" },
        { "d2", "lazy dog", "a dog and a fox" },
        { "d3", "fox in the forest", "fox fox fox" },
        { "d4", "river stone", "a stone in the river" } };

    private ManagedChannel channel;
    private SearchServiceGrpc.SearchServiceBlockingStub grpc;

    @Before
    public void setUpGrpcClient() throws IOException {
        String port = System.getProperty(GRPC_PORT);
        assumeTrue(GRPC_PORT + " is not set; run the integTestGrpc task", port != null);
        String restHost = System.getProperty("tests.rest.cluster").split(",")[0];
        String host = restHost.substring(0, restHost.lastIndexOf(':'));
        channel = ManagedChannelBuilder.forAddress(host, Integer.parseInt(port)).usePlaintext().build();
        grpc = SearchServiceGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);

        client().performRequest(new Request("PUT", "/_ltr"));
        createDataIndex();
        createFeatureSet();
        createModel(MODEL, Map.of("title_query", 0.3, "body_query", 0.6));
    }

    @After
    public void cleanUp() throws IOException {
        if (channel != null) {
            channel.shutdownNow();
        }
        // The store is deleted through LTR's API, before the base class wipes the cluster, as in RestoreToNewClusterIT.
        Request delete = new Request("DELETE", "/_ltr");
        delete.addParameter("ignore", "404");
        client().performRequest(delete);
    }

    public void testSltrAsMainQuery_whenSearchedOverGrpc_thenMatchesRest() throws IOException {
        Map<String, Double> overRest = searchOverRest(Map.of("query", Map.of("sltr", sltrBody())));

        SearchResponse response = grpc.search(searchRequest(SearchRequestBody.newBuilder().setQuery(sltrContainer(sltrProto()))));

        assertSameHits(overRest, scores(response));
    }

    public void testSltrWithParams_whenKeywordsChange_thenScoresFollowParams() throws IOException {
        SearchResponse fox = grpc.search(searchRequest(SearchRequestBody.newBuilder().setQuery(sltrContainer(sltrProto("fox")))));
        SearchResponse stone = grpc.search(searchRequest(SearchRequestBody.newBuilder().setQuery(sltrContainer(sltrProto("stone")))));

        assertEquals("stone should rank d4 first", "d4", scores(stone).keySet().iterator().next());
        assertNotEquals("fox should not rank d4 first", "d4", scores(fox).keySet().iterator().next());
    }

    public void testSltrWithUnknownModel_whenSearchedOverGrpc_thenFailsWithError() {
        StoredLtrQuery.Builder sltr = StoredLtrQuery.newBuilder().setModel("no_such_model").setParams(params(KEYWORDS));

        StatusRuntimeException e = expectThrows(
            StatusRuntimeException.class,
            () -> grpc.search(searchRequest(SearchRequestBody.newBuilder().setQuery(sltrContainer(sltr))))
        );

        assertTrue("unexpected error: " + e.getMessage(), e.getMessage().contains("no_such_model"));
    }

    private static SearchRequest searchRequest(SearchRequestBody.Builder body) {
        return SearchRequest.newBuilder().addIndex(DATA_INDEX).setSearchRequestBody(body.setSize(10)).build();
    }

    private static QueryContainer sltrContainer(StoredLtrQuery.Builder sltr) {
        return QueryContainer.newBuilder().setSltr(sltr).build();
    }

    private static StoredLtrQuery.Builder sltrProto() {
        return sltrProto(KEYWORDS);
    }

    private static StoredLtrQuery.Builder sltrProto(String keywords) {
        return StoredLtrQuery.newBuilder().setModel(MODEL).setParams(params(keywords));
    }

    private static ObjectMap params(String keywords) {
        return ObjectMap.newBuilder().putFields("keywords", ObjectMap.Value.newBuilder().setString(keywords).build()).build();
    }

    private static Map<String, Object> sltrBody() {
        return Map.of("model", MODEL, "params", Map.of("keywords", KEYWORDS));
    }

    /** Hit scores by document id, in rank order. */
    private static Map<String, Double> scores(SearchResponse response) {
        Map<String, Double> scores = new LinkedHashMap<>();
        response.getHits().getHitsList().forEach(hit -> scores.put(hit.getXId(), hit.getXScore().getDouble()));
        return scores;
    }

    private static void assertSameHits(Map<String, Double> expected, Map<String, Double> actual) {
        assertFalse("the search found no documents", expected.isEmpty());
        assertEquals("documents, in rank order", new ArrayList<>(expected.keySet()), new ArrayList<>(actual.keySet()));
        expected.forEach((id, score) -> assertEquals("score of " + id, score, actual.get(id), SCORE_DELTA));
    }

    private Map<String, Double> searchOverRest(Map<String, Object> body) throws IOException {
        Request request = new Request("POST", "/" + DATA_INDEX + "/_search");
        request.addParameter("_source", "false");
        request.addParameter("size", "10");
        request.setJsonEntity(XContentFactory.jsonBuilder().map(body).toString());
        List<?> hits = (List<?>) XContentMapValues.extractValue("hits.hits", entityAsMap(client().performRequest(request)));
        Map<String, Double> scores = new LinkedHashMap<>();
        for (Object hit : hits) {
            Map<?, ?> h = (Map<?, ?>) hit;
            scores.put((String) h.get("_id"), ((Number) h.get("_score")).doubleValue());
        }
        return scores;
    }

    private void createDataIndex() throws IOException {
        Settings settings = Settings.builder().put("index.number_of_shards", 1).put("index.number_of_replicas", 0).build();
        createIndex(DATA_INDEX, settings, "\"properties\": {\"title\": {\"type\": \"text\"}, \"body\": {\"type\": \"text\"}}");
        for (String[] document : DOCUMENTS) {
            Request request = new Request("PUT", "/" + DATA_INDEX + "/_doc/" + document[0]);
            request.addParameter("refresh", "true");
            request
                .setJsonEntity(
                    XContentFactory
                        .jsonBuilder()
                        .startObject()
                        .field("title", document[1])
                        .field("body", document[2])
                        .endObject()
                        .toString()
                );
            client().performRequest(request);
        }
    }

    /** A feature set with a match feature on title and on body. */
    private void createFeatureSet() throws IOException {
        var body = XContentFactory.jsonBuilder().startObject().startObject("featureset").startArray("features");
        for (String field : List.of("title", "body")) {
            body
                .startObject()
                .field("name", field + "_query")
                .array("params", "keywords")
                .field("template_language", "mustache")
                .field("template", Map.of("match", Map.of(field, "{{keywords}}")))
                .endObject();
        }
        body.endArray().endObject().endObject();
        Request request = new Request("POST", "/_ltr/_featureset/" + FEATURE_SET);
        request.setJsonEntity(body.toString());
        client().performRequest(request);
    }

    private void createModel(String name, Map<String, Double> weights) throws IOException {
        var body = XContentFactory
            .jsonBuilder()
            .startObject()
            .startObject("model")
            .field("name", name)
            .startObject("model")
            .field("type", "model/linear")
            .field("definition", weights)
            .endObject()
            .endObject()
            .endObject();
        Request request = new Request("POST", "/_ltr/_featureset/" + FEATURE_SET + "/_createmodel");
        request.setJsonEntity(body.toString());
        client().performRequest(request);
    }
}
