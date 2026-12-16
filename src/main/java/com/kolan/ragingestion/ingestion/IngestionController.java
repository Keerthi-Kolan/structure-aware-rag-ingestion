package com.kolan.ragingestion.ingestion;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class IngestionController {

    private final IngestionService ingestionService;

    public IngestionController(IngestionService ingestionService) {
        this.ingestionService = ingestionService;
    }

    /**
     * Clears the pipeline's namespace and reloads it from knowledge/*.pdf.
     * Example: POST /api/ingest?pipeline=baseline
     * An unknown pipeline value returns 400 before anything is deleted.
     */
    @PostMapping("/ingest")
    public IngestionService.IngestionResult ingest(@RequestParam String pipeline) throws InterruptedException {
        return ingestionService.ingest(Pipeline.fromParam(pipeline));
    }

    /**
     * Runs the pipeline and returns its chunks as JSON. No embedding, no Pinecone, no deletes.
     * Example: GET /api/ingest/preview?pipeline=structured
     * An unknown pipeline value returns 400.
     */
    @GetMapping("/ingest/preview")
    public IngestionService.PreviewResult preview(@RequestParam String pipeline) {
        return ingestionService.preview(Pipeline.fromParam(pipeline));
    }
}
