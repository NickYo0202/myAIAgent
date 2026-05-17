package com.example.agentplatform.business.application.chat;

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

interface MemoryVectorStore {
    String upsert(LongTermMemoryRecord memory, MemoryVector vector);

    List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK);

    void delete(long memoryId);
}

class LocalMemoryVectorStore implements MemoryVectorStore {
    private final Map<Long, LocalMemoryVector> vectors = new ConcurrentHashMap<>();

    @Override
    public String upsert(LongTermMemoryRecord memory, MemoryVector vector) {
        vectors.put(memory.id(), new LocalMemoryVector(memory, vector));
        return String.valueOf(memory.id());
    }

    @Override
    public List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK) {
        return vectors.values().stream()
                .filter(item -> userId.equals(item.memory().userId()))
                .filter(item -> "ACTIVE".equals(item.memory().status()) || "PENDING_VECTOR".equals(item.memory().status()))
                .map(item -> new MemoryVectorHit(item.memory().id(), cosine(vector.values(), item.vector().values())))
                .filter(hit -> hit.score() > 0)
                .sorted(Comparator.comparingDouble(MemoryVectorHit::score).reversed())
                .limit(topK)
                .toList();
    }

    @Override
    public void delete(long memoryId) {
        vectors.remove(memoryId);
    }

    private double cosine(double[] left, double[] right) {
        if (left.length != right.length) {
            return 0;
        }
        double dot = 0;
        double leftNorm = 0;
        double rightNorm = 0;
        for (int i = 0; i < left.length; i++) {
            dot += left[i] * right[i];
            leftNorm += left[i] * left[i];
            rightNorm += right[i] * right[i];
        }
        return leftNorm == 0 || rightNorm == 0 ? 0 : dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }
}

class FallbackMemoryVectorStore implements MemoryVectorStore {
    private final MemoryVectorStore primary;
    private final MemoryVectorStore fallback;

    FallbackMemoryVectorStore(MemoryVectorStore primary, MemoryVectorStore fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public String upsert(LongTermMemoryRecord memory, MemoryVector vector) {
        fallback.upsert(memory, vector);
        try {
            return primary.upsert(memory, vector);
        } catch (Exception ignored) {
            return String.valueOf(memory.id());
        }
    }

    @Override
    public List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK) {
        try {
            List<MemoryVectorHit> hits = primary.search(userId, scopeType, scopeId, vector, topK);
            if (!hits.isEmpty()) {
                return hits;
            }
        } catch (Exception ignored) {
        }
        return fallback.search(userId, scopeType, scopeId, vector, topK);
    }

    @Override
    public void delete(long memoryId) {
        try {
            primary.delete(memoryId);
        } finally {
            fallback.delete(memoryId);
        }
    }
}

class MilvusMemoryVectorStore implements MemoryVectorStore {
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

    MilvusMemoryVectorStore(LongTermMemoryProperties properties, int dimensions) {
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

