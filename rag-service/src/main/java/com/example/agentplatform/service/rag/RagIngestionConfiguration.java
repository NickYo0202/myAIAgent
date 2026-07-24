package com.example.agentplatform.service.rag;

import com.example.agentplatform.util.rag.bm25.SimpleReranker;
import com.example.agentplatform.util.rag.chunk.HierarchicalChunker;
import com.example.agentplatform.util.rag.chunk.OpenAiSemanticBoundaryRefiner;
import com.example.agentplatform.util.rag.chunk.SemanticBoundaryRefiner;
import com.example.agentplatform.util.rag.embedding.BgeEmbeddingModel;
import com.example.agentplatform.util.rag.embedding.EmbeddingModel;
import com.example.agentplatform.util.rag.embedding.LocalEmbeddingModel;
import com.example.agentplatform.util.rag.parser.StructuredDocumentParser;
import com.example.agentplatform.util.rag.redis.CachedEmbeddingModel;
import com.example.agentplatform.util.rag.redis.RagRedisCache;
import com.example.agentplatform.util.rag.redis.RedisIngestJobQueue;
import com.example.agentplatform.util.rag.storage.DocumentObjectStore;
import com.example.agentplatform.util.rag.storage.MinioDocumentObjectStore;
import com.example.agentplatform.util.rag.vector.InMemoryVectorStore;
import com.example.agentplatform.util.rag.vector.MilvusVectorStore;
import com.example.agentplatform.util.rag.vector.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.InetAddress;
import java.time.Clock;
import java.util.UUID;

@Configuration
public class RagIngestionConfiguration {
    @Bean
    public Clock ingestionClock() {
        return Clock.systemUTC();
    }

    @Bean
    public DocumentIngestionLimits documentIngestionLimits() {
        return DocumentIngestionLimits.defaults();
    }

    @Bean
    public DocumentObjectStore documentObjectStore(
            @Value("${rag.ingestion.minio.endpoint:http://minio:9000}") String endpoint,
            @Value("${rag.ingestion.minio.access-key:minioadmin}") String accessKey,
            @Value("${rag.ingestion.minio.secret-key:minioadmin}") String secretKey,
            @Value("${rag.ingestion.minio.bucket:rag-documents}") String bucket) {
        return new MinioDocumentObjectStore(endpoint, accessKey, secretKey, bucket);
    }

    @Bean
    public IngestJobQueue ingestJobQueue(
            ObjectProvider<StringRedisTemplate> redis,
            @Value("${rag.ingestion.redis.stream:rag:ingest:jobs}") String stream,
            @Value("${rag.ingestion.redis.group:rag-ingestion-workers}") String group) {
        return new RedisIngestJobQueue(redis, stream, group);
    }

    @Bean
    public StructuredDocumentParser structuredDocumentParser() {
        return new StructuredDocumentParser();
    }

    @Bean
    public HierarchicalChunker hierarchicalChunker(
            @Value("${rag.ingestion.semantic-boundary.enabled:false}") boolean semanticEnabled,
            @Value("${rag.ingestion.semantic-boundary.base-url:${DEEPSEEK_BASE_URL:https://api.deepseek.com}}") String baseUrl,
            @Value("${rag.ingestion.semantic-boundary.api-key:${DEEPSEEK_API_KEY:}}") String apiKey,
            @Value("${rag.ingestion.semantic-boundary.model:${DEEPSEEK_MODEL:deepseek-chat}}") String model) {
        SemanticBoundaryRefiner refiner = new OpenAiSemanticBoundaryRefiner(
                semanticEnabled, baseUrl, apiKey, model);
        return new HierarchicalChunker(
                HierarchicalChunker.DEFAULT_PARENT_TARGET,
                HierarchicalChunker.DEFAULT_PARENT_MAX,
                HierarchicalChunker.DEFAULT_CHILD_MIN,
                HierarchicalChunker.DEFAULT_CHILD_TARGET,
                HierarchicalChunker.DEFAULT_CHILD_MAX,
                HierarchicalChunker.DEFAULT_CHILD_OVERLAP,
                refiner);
    }

    @Bean
    public EmbeddingModel ingestionEmbeddingModel(
            RagRedisCache cache,
            @Value("${rag.ingestion.embedding-provider:${RAG_EMBEDDING_PROVIDER:local}}") String provider,
            @Value("${rag.ingestion.embedding-model:${RAG_EMBEDDING_MODEL:local}}") String model) {
        EmbeddingModel delegate = "bge".equalsIgnoreCase(provider)
                ? new BgeEmbeddingModel()
                : new LocalEmbeddingModel();
        return new CachedEmbeddingModel(delegate, cache, model);
    }

    @Bean
    public VectorStore ingestionVectorStore(
            EmbeddingModel ingestionEmbeddingModel,
            @Value("${rag.ingestion.vector-store:${RAG_VECTOR_STORE:local}}") String provider) {
        if ("milvus".equalsIgnoreCase(provider)) {
            return new MilvusVectorStore(ingestionEmbeddingModel.dimensions());
        }
        return new InMemoryVectorStore(new SimpleReranker());
    }

    @Bean
    public KnowledgeSnapshotRefresher knowledgeSnapshotRefresher(
            IngestionRepository repository,
            RagRuntime runtime) {
        return new KnowledgeSnapshotRefresher(repository, runtime.knowledgeBase());
    }

    @Bean
    public DocumentIngestionService documentIngestionService(
            IngestionRepository repository,
            DocumentObjectStore objectStore,
            IngestJobQueue queue,
            Clock ingestionClock,
            DocumentIngestionLimits limits,
            VectorStore ingestionVectorStore) {
        return new DocumentIngestionService(
                repository, objectStore, queue, ingestionClock, limits, ingestionVectorStore);
    }

    @Bean
    public DocumentIngestionProcessor documentIngestionProcessor(
            IngestionRepository repository,
            DocumentObjectStore objectStore,
            StructuredDocumentParser parser,
            HierarchicalChunker chunker,
            EmbeddingModel ingestionEmbeddingModel,
            VectorStore ingestionVectorStore,
            KnowledgeSnapshotRefresher snapshotRefresher,
            Clock ingestionClock,
            DocumentIngestionLimits limits) {
        return new DocumentIngestionProcessor(
                repository, objectStore, parser, chunker, ingestionEmbeddingModel, ingestionVectorStore,
                snapshotRefresher, ingestionClock, limits);
    }

    @Bean
    public DocumentIngestionWorker documentIngestionWorker(
            IngestionRepository repository,
            IngestJobQueue queue,
            DocumentIngestionProcessor processor,
            VectorStore ingestionVectorStore,
            Clock ingestionClock) {
        return new DocumentIngestionWorker(
                repository, queue, processor, ingestionVectorStore, ingestionClock, workerId());
    }

    @Bean
    public LegacyChunkMigrationService legacyChunkMigrationService(
            IngestionRepository repository,
            EmbeddingModel ingestionEmbeddingModel,
            VectorStore ingestionVectorStore,
            Clock ingestionClock) {
        return new LegacyChunkMigrationService(
                repository, ingestionEmbeddingModel, ingestionVectorStore, ingestionClock);
    }

    private String workerId() {
        try {
            return InetAddress.getLocalHost().getHostName() + "-" + UUID.randomUUID();
        } catch (Exception ignored) {
            return "rag-worker-" + UUID.randomUUID();
        }
    }
}
