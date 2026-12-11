/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.o19s.es.ltr.query;

import java.util.List;
import java.util.Map;

import org.opensearch.common.settings.Settings;
import org.opensearch.index.query.MatchAllQueryBuilder;
import org.opensearch.index.query.QueryBuilder;
import org.opensearch.protobufs.MatchAllQuery;
import org.opensearch.protobufs.NullValue;
import org.opensearch.protobufs.ObjectMap;
import org.opensearch.protobufs.QueryContainer;
import org.opensearch.protobufs.StoredLtrQuery;
import org.opensearch.test.OpenSearchTestCase;
import org.opensearch.transport.grpc.spi.QueryBuilderProtoConverter;

import com.o19s.es.ltr.LtrQueryParserPlugin;

public class StoredLtrQueryBuilderProtoConverterTests extends OpenSearchTestCase {

    private StoredLtrQueryBuilderProtoConverter converter;

    @Override
    public void setUp() throws Exception {
        super.setUp();
        LtrQueryParserPlugin plugin = new StoredLtrQueryBuilderTests.TestPlugin(Settings.EMPTY);
        converter = new StoredLtrQueryBuilderProtoConverter(plugin);
    }

    private static QueryContainer container(StoredLtrQuery.Builder sltr) {
        return QueryContainer.newBuilder().setSltr(sltr).build();
    }

    private static ObjectMap.Value stringValue(String s) {
        return ObjectMap.Value.newBuilder().setString(s).build();
    }

    public void testHandledQueryCase() {
        assertEquals(QueryContainer.QueryContainerCase.SLTR, converter.getHandledQueryCase());
    }

    public void testFromProtoWithModel() {
        StoredLtrQuery.Builder sltr = StoredLtrQuery.newBuilder().setModel("my_model").setStore("my_store");

        StoredLtrQueryBuilder builder = (StoredLtrQueryBuilder) converter.fromProto(container(sltr));

        assertEquals("my_model", builder.modelName());
        assertEquals("my_store", builder.storeName());
        assertNull(builder.featureSetName());
        assertNull(builder.params());
        assertNull(builder.activeFeatures());
    }

    public void testFromProtoWithFeatureSet() {
        StoredLtrQuery.Builder sltr = StoredLtrQuery.newBuilder().setFeatureset("my_featureset");

        StoredLtrQueryBuilder builder = (StoredLtrQueryBuilder) converter.fromProto(container(sltr));

        assertEquals("my_featureset", builder.featureSetName());
        assertNull(builder.modelName());
        assertNull(builder.storeName());
    }

    public void testFromProtoAllScalarFields() {
        StoredLtrQuery.Builder sltr = StoredLtrQuery
            .newBuilder()
            .setModel("m")
            .setFeatureset("f")
            .setStore("s")
            .setCache(true)
            .setBoost(2.5f)
            .setXName("my_query")
            .addActiveFeatures("feat_a")
            .addActiveFeatures("feat_b");

        StoredLtrQueryBuilder builder = (StoredLtrQueryBuilder) converter.fromProto(container(sltr));

        assertEquals("m", builder.modelName());
        assertEquals("f", builder.featureSetName());
        assertEquals("s", builder.storeName());
        assertEquals(2.5f, builder.boost(), 0f);
        assertEquals("my_query", builder.queryName());
        assertEquals(List.of("feat_a", "feat_b"), builder.activeFeatures());
    }

    public void testFromProtoParams() {
        ObjectMap nested = ObjectMap.newBuilder().putFields("inner", stringValue("deep")).build();
        ObjectMap.ListValue list = ObjectMap.ListValue
            .newBuilder()
            .addValue(stringValue("a"))
            .addValue(ObjectMap.Value.newBuilder().setInt32(7))
            .build();
        ObjectMap params = ObjectMap
            .newBuilder()
            .putFields("query_text", stringValue("shoes"))
            .putFields("int32", ObjectMap.Value.newBuilder().setInt32(42).build())
            .putFields("int64", ObjectMap.Value.newBuilder().setInt64(1L << 40).build())
            .putFields("float", ObjectMap.Value.newBuilder().setFloat(1.5f).build())
            .putFields("double", ObjectMap.Value.newBuilder().setDouble(2.25d).build())
            .putFields("bool", ObjectMap.Value.newBuilder().setBool(true).build())
            .putFields("null", ObjectMap.Value.newBuilder().setNullValue(NullValue.NULL_VALUE_NULL).build())
            .putFields("list", ObjectMap.Value.newBuilder().setListValue(list).build())
            .putFields("object", ObjectMap.Value.newBuilder().setObjectMap(nested).build())
            .build();
        StoredLtrQuery.Builder sltr = StoredLtrQuery.newBuilder().setModel("m").setParams(params);

        StoredLtrQueryBuilder builder = (StoredLtrQueryBuilder) converter.fromProto(container(sltr));

        Map<String, Object> converted = builder.params();
        assertEquals("shoes", converted.get("query_text"));
        assertEquals(42, converted.get("int32"));
        assertEquals(1L << 40, converted.get("int64"));
        assertEquals(1.5f, converted.get("float"));
        assertEquals(2.25d, converted.get("double"));
        assertEquals(true, converted.get("bool"));
        assertTrue(converted.containsKey("null"));
        assertNull(converted.get("null"));
        assertEquals(List.of("a", 7), converted.get("list"));
        assertEquals(Map.of("inner", "deep"), converted.get("object"));
    }

    public void testFromProtoNullContainer() {
        expectThrows(IllegalArgumentException.class, () -> converter.fromProto(null));
    }

    public void testFromProtoWrongQueryCase() {
        QueryContainer other = QueryContainer.newBuilder().setMatchAll(MatchAllQuery.newBuilder()).build();
        IllegalArgumentException e = expectThrows(IllegalArgumentException.class, () -> converter.fromProto(other));
        assertTrue(e.getMessage().contains("sltr"));
    }

    public void testFromProtoEmptyContainer() {
        expectThrows(IllegalArgumentException.class, () -> converter.fromProto(QueryContainer.getDefaultInstance()));
    }

    public void testResultIsNotMatchAll() {
        QueryBuilder qb = converter.fromProto(container(StoredLtrQuery.newBuilder().setModel("m")));
        assertFalse(qb instanceof MatchAllQueryBuilder);
        assertEquals(StoredLtrQueryBuilder.NAME, qb.getWriteableName());
    }

    public void testServiceDescriptorRegistersConverter() {
        boolean found = false;
        // The converter has no no-arg constructor, so ServiceLoader cannot instantiate it; read the descriptor instead.
        try (var in = getClass().getClassLoader().getResourceAsStream("META-INF/services/" + QueryBuilderProtoConverter.class.getName())) {
            assertNotNull("service descriptor missing", in);
            String content = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            for (String line : content.split("\\R")) {
                if (line.trim().equals(StoredLtrQueryBuilderProtoConverter.class.getName())) {
                    found = true;
                }
            }
        } catch (java.io.IOException e) {
            fail(e.getMessage());
        }
        assertTrue(found);
    }
}
