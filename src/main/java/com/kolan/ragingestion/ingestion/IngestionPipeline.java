package com.kolan.ragingestion.ingestion;

import org.springframework.ai.document.Document;
import org.springframework.core.io.Resource;

import java.util.List;

/**
 * Turns one PDF into chunks. A pipeline never talks to the vector store:
 * storing (embedding, batching, namespaces) is IngestionService's job.
 * That lets us inspect chunks without spending embedding quota.
 */
public interface IngestionPipeline {

    Pipeline id();

    List<Document> chunk(Resource pdf);
}
