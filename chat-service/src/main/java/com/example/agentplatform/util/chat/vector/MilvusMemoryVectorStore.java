package com.example.agentplatform.util.chat.vector;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.AddFieldReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.InsertReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.response.SearchResp;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MilvusMemoryVectorStore implements MemoryVectorStore {
    private static final String ID = "id";
    private static final String MEMORY_ID = "memory_id";
    private static final String USER_ID = "user_id";
    private static final String MEMORY_TYPE = "memory_type";
    private static final String SCOPE_TYPE = "scope_type";
    private static final String SCOPE_ID = "scope_id";
    private static final String STATUS = "status";
    private static final String CONTENT = "content";
    private static final String VECTOR = "embedding";

    private final Gson gson = new Gson();
    private final LongTermMemoryProperties properties;
    private final int dimensions;
    private MilvusClientV2 client;
    private boolean initialized;

    public MilvusMemoryVectorStore(LongTermMemoryProperties properties, int dimensions) {
        this.properties = properties;
        this.dimensions = dimensions;
    }

    @Override
    public synchronized String upsert(LongTermMemoryRecord memory, MemoryVector vector) {
        ensureReady();
        String id = String.valueOf(memory.id());
        JsonObject row = new JsonObject();
        row.addProperty(ID, id);
        row.addProperty(MEMORY_ID, memory.id());
        row.addProperty(USER_ID, memory.userId());
        row.addProperty(MEMORY_TYPE, memory.memoryType());
        row.addProperty(SCOPE_TYPE, memory.scopeType());
        row.addProperty(SCOPE_ID, memory.scopeId());
        row.addProperty(STATUS, "ACTIVE");
        row.addProperty(CONTENT, memory.content());
        row.add(VECTOR, gson.toJsonTree(toFloatList(vector.values())));
        client.delete(DeleteReq.builder().collectionName(properties.collectionName()).filter(MEMORY_ID + " == " + memory.id()).build());
        client.insert(InsertReq.builder().collectionName(properties.collectionName()).data(Collections.singletonList(row)).build());
        return id;
    }

    @Override
    public synchronized List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK) {
        ensureReady();
        String filter = USER_ID + " == \"" + escape(userId) + "\" && " + STATUS + " == \"ACTIVE\" && "
                + SCOPE_TYPE + " == \"" + escape(scopeType) + "\" && " + SCOPE_ID + " == \"" + escape(scopeId) + "\"";
        SearchResp response = client.search(SearchReq.builder()
                .collectionName(properties.collectionName())
                .data(Collections.singletonList(new FloatVec(toFloatArray(vector.values()))))
                .topK(topK)
                .filter(filter)
                .outputFields(List.of(MEMORY_ID))
                .build());
        if (response.getSearchResults().isEmpty()) {
            return List.of();
        }
        return response.getSearchResults().get(0).stream()
                .map(result -> new MemoryVectorHit(longValue(result.getEntity().get(MEMORY_ID)), result.getScore()))
                .toList();
    }

    @Override
    public synchronized void delete(long memoryId) {
        ensureReady();
        client.delete(DeleteReq.builder().collectionName(properties.collectionName()).filter(MEMORY_ID + " == " + memoryId).build());
    }

    private void ensureReady() {
        if (initialized) {
            return;
        }
        var builder = ConnectConfig.builder().uri(properties.milvusUri());
        if (!properties.milvusToken().isBlank()) {
            builder.token(properties.milvusToken());
        }
        client = new MilvusClientV2(builder.build());
        if (!client.hasCollection(HasCollectionReq.builder().collectionName(properties.collectionName()).build())) {
            CreateCollectionReq.CollectionSchema schema = client.createSchema();
            schema.addField(AddFieldReq.builder().fieldName(ID).dataType(DataType.VarChar).isPrimaryKey(Boolean.TRUE).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(MEMORY_ID).dataType(DataType.Int64).build());
            schema.addField(AddFieldReq.builder().fieldName(USER_ID).dataType(DataType.VarChar).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(MEMORY_TYPE).dataType(DataType.VarChar).maxLength(64).build());
            schema.addField(AddFieldReq.builder().fieldName(SCOPE_TYPE).dataType(DataType.VarChar).maxLength(32).build());
            schema.addField(AddFieldReq.builder().fieldName(SCOPE_ID).dataType(DataType.VarChar).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(STATUS).dataType(DataType.VarChar).maxLength(32).build());
            schema.addField(AddFieldReq.builder().fieldName(CONTENT).dataType(DataType.VarChar).maxLength(4096).build());
            schema.addField(AddFieldReq.builder().fieldName(VECTOR).dataType(DataType.FloatVector).dimension(dimensions).build());
            IndexParam indexParam = IndexParam.builder()
                    .fieldName(VECTOR)
                    .metricType(IndexParam.MetricType.COSINE)
                    .build();
            client.createCollection(CreateCollectionReq.builder()
                    .collectionName(properties.collectionName())
                    .collectionSchema(schema)
                    .indexParams(Collections.singletonList(indexParam))
                    .build());
        }
        client.loadCollection(LoadCollectionReq.builder().collectionName(properties.collectionName()).build());
        initialized = true;
    }

    private List<Float> toFloatList(double[] values) {
        List<Float> result = new ArrayList<>(values.length);
        for (double value : values) {
            result.add((float) value);
        }
        return result;
    }

    private float[] toFloatArray(double[] values) {
        float[] result = new float[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = (float) values[i];
        }
        return result;
    }

    private long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }

    private String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
