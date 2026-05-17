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

import com.example.agentplatform.common.web.ApiResponse;
import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.common.redis.AgentRedisTtl;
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
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.text.BreakIterator;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public class MilvusVectorStore implements VectorStore {
    private static final String ID = "id";
    private static final String VECTOR = "embedding";
    private static final String DOCUMENT_ID = "document_id";
    private static final String SOURCE = "source";
    private static final String CHUNK_INDEX = "chunk_index";
    private static final String CONTENT = "content";

    private final Gson gson = new Gson();
    private final int dimensions;
    private final String uri = envOrDefault("MILVUS_URI", "http://milvus:19530");
    private final String token = envOrDefault("MILVUS_TOKEN", "");
    private final String collection = envOrDefault("MILVUS_COLLECTION", "agent_knowledge_chunks");
    private MilvusClientV2 client;
    private boolean initialized;

    public MilvusVectorStore(int dimensions) {
        this.dimensions = dimensions;
    }

    @Override
    public synchronized void add(KnowledgeChunk chunk, Vector embedding) {
        ensureReady();
        JsonObject row = new JsonObject();
        row.addProperty(ID, chunk.id());
        row.add(VECTOR, gson.toJsonTree(toFloatList(embedding.values())));
        row.addProperty(DOCUMENT_ID, chunk.documentId());
        row.addProperty(SOURCE, chunk.source());
        row.addProperty(CHUNK_INDEX, chunk.chunkIndex());
        row.addProperty(CONTENT, chunk.content());
        client.insert(InsertReq.builder().collectionName(collection).data(Collections.singletonList(row)).build());
    }

    @Override
    public synchronized List<KnowledgeChunk> search(String question, Vector queryVector, int topK) {
        ensureReady();
        SearchResp response = client.search(SearchReq.builder()
                .collectionName(collection)
                .data(Collections.singletonList(new FloatVec(toFloatArray(queryVector.values()))))
                .topK(topK)
                .outputFields(List.of(ID, DOCUMENT_ID, SOURCE, CHUNK_INDEX, CONTENT))
                .build());
        if (response.getSearchResults().isEmpty()) {
            return List.of();
        }
        return response.getSearchResults().get(0).stream()
                .map(result -> {
                    Map<String, Object> entity = result.getEntity();
                    return new KnowledgeChunk(
                            value(entity.get(ID), String.valueOf(result.getId())),
                            value(entity.get(DOCUMENT_ID), ""),
                            value(entity.get(SOURCE), "unknown"),
                            intValue(entity.get(CHUNK_INDEX)),
                            value(entity.get(CONTENT), ""),
                            result.getScore()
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
            schema.addField(AddFieldReq.builder().fieldName(VECTOR).dataType(DataType.FloatVector).dimension(dimensions).build());
            schema.addField(AddFieldReq.builder().fieldName(DOCUMENT_ID).dataType(DataType.VarChar).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(SOURCE).dataType(DataType.VarChar).maxLength(512).build());
            schema.addField(AddFieldReq.builder().fieldName(CHUNK_INDEX).dataType(DataType.Int64).build());
            schema.addField(AddFieldReq.builder().fieldName(CONTENT).dataType(DataType.VarChar).maxLength(8192).build());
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

    private String escapeFilterValue(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String envOrDefault(String name, String fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        return value.isBlank() ? fallback : value;
    }
}
