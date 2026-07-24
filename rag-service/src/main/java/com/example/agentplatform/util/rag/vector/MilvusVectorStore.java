package com.example.agentplatform.util.rag.vector;

import com.example.agentplatform.domain.rag.Vector;

import com.example.agentplatform.controller.rag.*;
import com.example.agentplatform.service.rag.*;
import com.example.agentplatform.domain.rag.*;
import com.example.agentplatform.dao.rag.*;
import com.example.agentplatform.util.rag.bm25.*;
import com.example.agentplatform.util.rag.chunk.*;
import com.example.agentplatform.util.rag.embedding.*;
import com.example.agentplatform.util.rag.parser.*;
import com.example.agentplatform.util.rag.redis.*;
import com.example.agentplatform.util.rag.vector.*;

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
import io.milvus.v2.service.vector.request.QueryReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.UpsertReq;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.utility.request.FlushReq;
import io.milvus.v2.service.vector.response.QueryResp;
import io.milvus.v2.service.vector.response.SearchResp;

import org.springframework.web.bind.annotation.*;

import java.util.*;

public class MilvusVectorStore implements VectorStore {
    private static final String ID = "id";
    private static final String CHUNK_ID = "chunk_id";
    private static final String VECTOR = "embedding";
    private static final String DOCUMENT_ID = "document_id";
    private static final String KB_ID = "kb_id";
    private static final String OWNER_USER_ID = "owner_user_id";
    private static final String GENERATION_ID = "generation_id";
    private static final String CHUNK_LEVEL = "chunk_level";
    private static final String PARENT_CHUNK_ID = "parent_chunk_id";
    private static final String SOURCE = "source";
    private static final String CHUNK_INDEX = "chunk_index";
    private static final String CONTENT = "content";
    private static final String SOURCE_ANCHOR = "source_anchor";

    private final Gson gson = new Gson();
    private final int dimensions;
    private final String uri = envOrDefault("MILVUS_URI", "http://milvus:19530");
    private final String token = envOrDefault("MILVUS_TOKEN", "");
    private final String legacyCollection = envOrDefault("MILVUS_COLLECTION", "agent_knowledge_chunks_bge_small_zh");
    private final String collection = envOrDefault("MILVUS_COLLECTION_V2", legacyCollection + "_v2");
    private MilvusClientV2 client;
    private boolean initialized;

    public MilvusVectorStore(int dimensions) {
        this.dimensions = dimensions;
    }

    @Override
    public synchronized void add(KnowledgeChunk chunk, Vector embedding) {
        writeBatch(List.of(chunk), List.of(embedding));
    }

    @Override
    public synchronized void writeBatch(List<KnowledgeChunk> chunks, List<Vector> embeddings) {
        if (chunks == null || embeddings == null || chunks.size() != embeddings.size()) {
            throw new IllegalArgumentException("Milvus 批次的 chunk 与 embedding 数量不一致。");
        }
        if (chunks.isEmpty()) {
            return;
        }
        if (chunks.size() > 100) {
            throw new IllegalArgumentException("单次 Milvus 写入最多 100 条。");
        }
        ensureReady();
        List<JsonObject> rows = new ArrayList<>(chunks.size());
        for (int index = 0; index < chunks.size(); index++) {
            KnowledgeChunk chunk = chunks.get(index);
            JsonObject row = new JsonObject();
            row.addProperty(ID, chunk.vectorId());
            row.addProperty(CHUNK_ID, chunk.id());
            row.add(VECTOR, gson.toJsonTree(toFloatList(embeddings.get(index).values())));
            row.addProperty(DOCUMENT_ID, chunk.documentId());
            row.addProperty(KB_ID, chunk.kbId());
            row.addProperty(OWNER_USER_ID, chunk.ownerUserId());
            row.addProperty(GENERATION_ID, chunk.generationId());
            row.addProperty(CHUNK_LEVEL, chunk.chunkLevel());
            row.addProperty(PARENT_CHUNK_ID, chunk.parentChunkId());
            row.addProperty(SOURCE, chunk.source());
            row.addProperty(CHUNK_INDEX, chunk.chunkIndex());
            row.addProperty(CONTENT, chunk.content());
            row.addProperty(SOURCE_ANCHOR, chunk.sourceAnchor());
            rows.add(row);
        }
        client.upsert(UpsertReq.builder().collectionName(collection).data(rows).build());
    }

    @Override
    public synchronized List<KnowledgeChunk> search(String question, Vector queryVector, int topK) {
        return search(question, queryVector, topK, null, null, Set.of());
    }

    @Override
    public synchronized List<KnowledgeChunk> search(String question,
                                                    Vector queryVector,
                                                    int topK,
                                                    String ownerUserId,
                                                    String kbId,
                                                    Set<String> activeGenerationIds) {
        return search(
                question, queryVector, topK, ownerUserId, kbId, activeGenerationIds, Set.of());
    }

    @Override
    public synchronized List<KnowledgeChunk> search(String question,
                                                    Vector queryVector,
                                                    int topK,
                                                    String ownerUserId,
                                                    String kbId,
                                                    Set<String> activeGenerationIds,
                                                    Set<String> activeChunkIds) {
        ensureReady();
        String v2Filter = scopedFilter(ownerUserId, kbId, activeGenerationIds);
        List<KnowledgeChunk> v2Results = searchCollection(collection, queryVector, topK, true, v2Filter);
        List<KnowledgeChunk> legacyResults = List.of();
        int legacyTopK = Math.min(Math.max(topK * 5, topK), 1_000);
        if (!legacyCollection.equals(collection)
                && client.hasCollection(HasCollectionReq.builder().collectionName(legacyCollection).build())) {
            legacyResults = searchLegacyScoped(
                    queryVector, legacyTopK, ownerUserId, activeChunkIds);
        }
        boolean scoped = ownerUserId != null && !ownerUserId.isBlank();
        int candidateLimit = scoped ? topK + legacyTopK : topK;
        return mergeDualReadCandidates(v2Results, legacyResults, candidateLimit);
    }

    private List<KnowledgeChunk> searchLegacyScoped(Vector queryVector,
                                                    int topK,
                                                    String ownerUserId,
                                                    Set<String> activeChunkIds) {
        if (ownerUserId == null || ownerUserId.isBlank()) {
            return searchCollection(legacyCollection, queryVector, topK, false, "");
        }
        if (activeChunkIds == null || activeChunkIds.isEmpty()) {
            return List.of();
        }
        List<String> ids = activeChunkIds.stream().sorted().toList();
        List<KnowledgeChunk> candidates = new ArrayList<>();
        for (int start = 0; start < ids.size(); start += 500) {
            int end = Math.min(ids.size(), start + 500);
            candidates.addAll(searchCollection(
                    legacyCollection, queryVector, topK, false,
                    legacyIdFilter(ids.subList(start, end))));
        }
        return mergeDualReadCandidates(List.of(), candidates, topK);
    }

    static String legacyIdFilter(List<String> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return ID + " in []";
        }
        return ID + " in [" + chunkIds.stream()
                .map(value -> "\"" + escapeFilterValue(value) + "\"")
                .collect(java.util.stream.Collectors.joining(",")) + "]";
    }

    static List<KnowledgeChunk> mergeDualReadCandidates(List<KnowledgeChunk> v2Results,
                                                        List<KnowledgeChunk> legacyResults,
                                                        int limit) {
        Map<String, KnowledgeChunk> merged = new LinkedHashMap<>();
        safe(v2Results).forEach(chunk -> merged.put(chunk.id(), chunk));
        safe(legacyResults).forEach(chunk -> merged.putIfAbsent(chunk.id(), chunk));
        return merged.values().stream()
                .sorted(Comparator.comparingDouble(KnowledgeChunk::score).reversed())
                .limit(Math.max(1, limit))
                .toList();
    }

    private static List<KnowledgeChunk> safe(List<KnowledgeChunk> chunks) {
        return chunks == null ? List.of() : chunks;
    }

    private List<KnowledgeChunk> searchCollection(String collectionName,
                                                  Vector queryVector,
                                                  int topK,
                                                  boolean v2,
                                                  String filter) {
        SearchReq.SearchReqBuilder builder = SearchReq.builder()
                .collectionName(collectionName)
                .data(Collections.singletonList(new FloatVec(toFloatArray(queryVector.values()))))
                .topK(topK)
                .outputFields(v2
                        ? List.of(ID, CHUNK_ID, DOCUMENT_ID, KB_ID, OWNER_USER_ID, GENERATION_ID, CHUNK_LEVEL,
                        PARENT_CHUNK_ID, SOURCE, CHUNK_INDEX, CONTENT, SOURCE_ANCHOR)
                        : List.of(ID, DOCUMENT_ID, SOURCE, CHUNK_INDEX, CONTENT));
        if (filter != null && !filter.isBlank()) {
            builder.filter(filter);
        }
        SearchResp response = client.search(builder.build());
        if (response.getSearchResults().isEmpty()) {
            return List.of();
        }
        return response.getSearchResults().get(0).stream()
                .map(result -> {
                    Map<String, Object> entity = result.getEntity();
                    if (!v2) {
                        return new KnowledgeChunk(
                                value(entity.get(ID), String.valueOf(result.getId())),
                                value(entity.get(DOCUMENT_ID), ""),
                                value(entity.get(SOURCE), "unknown"),
                                intValue(entity.get(CHUNK_INDEX)),
                                value(entity.get(CONTENT), ""),
                                result.getScore()
                        );
                    }
                    String vectorId = value(entity.get(ID), String.valueOf(result.getId()));
                    String id = value(entity.get(CHUNK_ID), vectorId);
                    String content = value(entity.get(CONTENT), "");
                    return new KnowledgeChunk(
                            id,
                            value(entity.get(DOCUMENT_ID), ""),
                            value(entity.get(KB_ID), "default"),
                            value(entity.get(SOURCE), "unknown"),
                            "",
                            "",
                            0,
                            intValue(entity.get(CHUNK_INDEX)),
                            content,
                            List.of(),
                            0,
                            Map.of(),
                            vectorId,
                            "",
                            result.getScore(),
                            value(entity.get(OWNER_USER_ID), "legacy-user"),
                            "PRIVATE",
                            value(entity.get(GENERATION_ID), "legacy"),
                            value(entity.get(CHUNK_LEVEL), "CHILD"),
                            value(entity.get(PARENT_CHUNK_ID), ""),
                            0,
                            value(entity.get(SOURCE_ANCHOR), ""),
                            content,
                            "",
                            "",
                            0,
                            0
                    );
                })
                .toList();
    }

    @Override
    public synchronized void deleteByDocumentId(String documentId) {
        ensureReady();
        client.delete(DeleteReq.builder()
                .collectionName(collection)
                .filter(DOCUMENT_ID + " == \"" + escapeFilterValue(documentId) + "\"")
                .build());
        if (!legacyCollection.equals(collection)
                && client.hasCollection(HasCollectionReq.builder().collectionName(legacyCollection).build())) {
            client.delete(DeleteReq.builder()
                    .collectionName(legacyCollection)
                    .filter(DOCUMENT_ID + " == \"" + escapeFilterValue(documentId) + "\"")
                    .build());
        }
    }

    @Override
    public synchronized boolean flushAndVerify(String generationId, int expectedCount) {
        ensureReady();
        client.flush(FlushReq.builder()
                .collectionNames(List.of(collection))
                .waitFlushedTimeoutMs(30_000L)
                .build());
        QueryResp response = client.query(QueryReq.builder()
                .collectionName(collection)
                .filter(GENERATION_ID + " == \"" + escapeFilterValue(generationId)
                        + "\" && " + CHUNK_LEVEL + " == \"CHILD\"")
                .outputFields(List.of("count(*)"))
                .build());
        if (response.getQueryResults().isEmpty()) {
            return expectedCount == 0;
        }
        Object count = response.getQueryResults().get(0).getEntity().get("count(*)");
        return count instanceof Number number && number.longValue() == expectedCount;
    }

    @Override
    public synchronized void deleteGeneration(String generationId) {
        ensureReady();
        client.delete(DeleteReq.builder()
                .collectionName(collection)
                .filter(GENERATION_ID + " == \"" + escapeFilterValue(generationId) + "\"")
                .build());
    }

    private void ensureReady() {
        if (initialized) {
            return;
        }
        var builder = ConnectConfig.builder().uri(uri);
        if (!token.isBlank()) {
            builder.token(token);
        }
        client = new MilvusClientV2(builder.build());
        if (!client.hasCollection(HasCollectionReq.builder().collectionName(collection).build())) {
            CreateCollectionReq.CollectionSchema schema = client.createSchema();
            schema.addField(AddFieldReq.builder().fieldName(ID).dataType(DataType.VarChar).isPrimaryKey(Boolean.TRUE).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(CHUNK_ID).dataType(DataType.VarChar).maxLength(256).build());
            schema.addField(AddFieldReq.builder().fieldName(VECTOR).dataType(DataType.FloatVector).dimension(dimensions).build());
            schema.addField(AddFieldReq.builder().fieldName(DOCUMENT_ID).dataType(DataType.VarChar).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(KB_ID).dataType(DataType.VarChar).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(OWNER_USER_ID).dataType(DataType.VarChar).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(GENERATION_ID).dataType(DataType.VarChar).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(CHUNK_LEVEL).dataType(DataType.VarChar).maxLength(16).build());
            schema.addField(AddFieldReq.builder().fieldName(PARENT_CHUNK_ID).dataType(DataType.VarChar).maxLength(256).build());
            schema.addField(AddFieldReq.builder().fieldName(SOURCE).dataType(DataType.VarChar).maxLength(512).build());
            schema.addField(AddFieldReq.builder().fieldName(CHUNK_INDEX).dataType(DataType.Int64).build());
            schema.addField(AddFieldReq.builder().fieldName(CONTENT).dataType(DataType.VarChar).maxLength(65535).build());
            schema.addField(AddFieldReq.builder().fieldName(SOURCE_ANCHOR).dataType(DataType.VarChar).maxLength(1024).build());
            IndexParam indexParam = IndexParam.builder()
                    .fieldName(VECTOR)
                    .metricType(IndexParam.MetricType.COSINE)
                    .build();
            client.createCollection(CreateCollectionReq.builder()
                    .collectionName(collection)
                    .collectionSchema(schema)
                    .indexParams(Collections.singletonList(indexParam))
                    .build());
        }
        client.loadCollection(LoadCollectionReq.builder().collectionName(collection).build());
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

    private String value(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }

    private int intValue(Object value) {
        return value instanceof Number number ? number.intValue() : Integer.parseInt(String.valueOf(value));
    }

    private static String escapeFilterValue(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String scopedFilter(String ownerUserId, String kbId, Set<String> activeGenerationIds) {
        List<String> expressions = new ArrayList<>();
        expressions.add(CHUNK_LEVEL + " == \"CHILD\"");
        if (ownerUserId != null && !ownerUserId.isBlank()) {
            expressions.add(OWNER_USER_ID + " == \"" + escapeFilterValue(ownerUserId) + "\"");
        }
        if (kbId != null && !kbId.isBlank()) {
            expressions.add(KB_ID + " == \"" + escapeFilterValue(kbId) + "\"");
        }
        if (activeGenerationIds != null && !activeGenerationIds.isEmpty()) {
            String values = activeGenerationIds.stream()
                    .map(value -> "\"" + escapeFilterValue(value) + "\"")
                    .collect(java.util.stream.Collectors.joining(","));
            expressions.add(GENERATION_ID + " in [" + values + "]");
        }
        return String.join(" && ", expressions);
    }

    private String envOrDefault(String name, String fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        return value.isBlank() ? fallback : value;
    }
}
