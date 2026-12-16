package com.kolan.ragingestion.ingestion;

import io.pinecone.clients.Index;
import io.pinecone.clients.Pinecone;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.pinecone.PineconeVectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Runs a pipeline over every PDF in knowledge/ and stores the chunks in that pipeline's
 * Pinecone namespace. Storage concerns (clearing, batching, rate limits) live here, once,
 * so both pipelines are stored the same way.
 */
@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);

    // Gemini free tier allows ~100 embedding requests/minute.
    private static final int BATCH_SIZE = 90;
    private static final long PAUSE_BETWEEN_BATCHES_MS = 61_000;

    private final PineconeVectorStore vectorStore;
    private final Map<Pipeline, IngestionPipeline> pipelines = new EnumMap<>(Pipeline.class);
    private final String indexName;

    @Value("classpath*:knowledge/*.pdf")
    private Resource[] documents;

    public IngestionService(PineconeVectorStore vectorStore,
                            List<IngestionPipeline> pipelineBeans,
                            @Value("${spring.ai.vectorstore.pinecone.index-name}") String indexName) {
        this.vectorStore = vectorStore;
        this.indexName = indexName;
        pipelineBeans.forEach(p -> pipelines.put(p.id(), p));
    }

    public record IngestionResult(String pipeline, String namespace, List<String> files, int chunks) {}

    public record PreviewChunk(int index, String text) {}

    public record PreviewResult(String pipeline, int chunkCount, List<PreviewChunk> chunks) {}

    public IngestionResult ingest(Pipeline pipeline) throws InterruptedException {
        // Chunk first, so a reading error leaves the old vectors untouched.
        List<String> files = new ArrayList<>();
        List<Document> chunks = chunkAll(pipeline, files);

        clearNamespace(pipeline.namespace());
        store(chunks, pipeline.namespace());

        log.info("[{}] stored {} chunks in namespace '{}'", pipeline, chunks.size(), pipeline.namespace());
        return new IngestionResult(pipeline.name(), pipeline.namespace(), files, chunks.size());
    }

    /**
     * Runs the pipeline and returns the chunks without embedding or storing them.
     * Read-only: no Pinecone calls, no embedding quota used.
     */
    public PreviewResult preview(Pipeline pipeline) {
        List<Document> chunks = chunkAll(pipeline, new ArrayList<>());
        List<PreviewChunk> preview = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            preview.add(new PreviewChunk(i, chunks.get(i).getText()));
        }
        return new PreviewResult(pipeline.name(), chunks.size(), preview);
    }

    /** Chunks every PDF in knowledge/ with the given pipeline; adds each file name to {@code files}. */
    private List<Document> chunkAll(Pipeline pipeline, List<String> files) {
        IngestionPipeline impl = pipelines.get(pipeline);
        if (impl == null) {
            throw new IllegalStateException("No IngestionPipeline bean for " + pipeline);
        }

        List<Document> chunks = new ArrayList<>();
        for (Resource pdf : documents) {
            List<Document> fileChunks = impl.chunk(pdf);
            log.info("[{}] {} -> {} chunks", pipeline, pdf.getFilename(), fileChunks.size());
            files.add(pdf.getFilename());
            chunks.addAll(fileChunks);
        }
        return chunks;
    }

    /**
     * Deletes every vector in the namespace. Spring AI's VectorStore can only delete by id,
     * so we use the native Pinecone client. Pinecone returns an error when deleting a
     * namespace that doesn't exist yet (first run), so we check first.
     */
    private void clearNamespace(String namespace) {
        Pinecone pinecone = vectorStore.<Pinecone>getNativeClient()
                .orElseThrow(() -> new IllegalStateException("Pinecone native client not available"));
        // Not closed: the client caches this connection and the vector store reuses it.
        Index index = pinecone.getIndexConnection(indexName);

        if (index.describeIndexStats().containsNamespaces(namespace)) {
            index.deleteAll(namespace);
            log.info("Cleared namespace '{}'", namespace);
        } else {
            log.info("Namespace '{}' does not exist yet - nothing to clear", namespace);
        }
    }

    private void store(List<Document> chunks, String namespace) throws InterruptedException {
        for (int start = 0; start < chunks.size(); start += BATCH_SIZE) {
            if (start > 0) {
                log.info("Waiting {}s for the embedding rate limit...", PAUSE_BETWEEN_BATCHES_MS / 1000);
                Thread.sleep(PAUSE_BETWEEN_BATCHES_MS);
            }
            List<Document> batch = chunks.subList(start, Math.min(start + BATCH_SIZE, chunks.size()));
            vectorStore.add(batch, namespace);
            log.info("Stored {}/{} chunks in '{}'", start + batch.size(), chunks.size(), namespace);
        }
    }
}
