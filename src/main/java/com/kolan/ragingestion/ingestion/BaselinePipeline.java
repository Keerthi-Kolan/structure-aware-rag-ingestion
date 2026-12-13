package com.kolan.ragingestion.ingestion;

import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Spring AI's default ingestion, exactly as the documentation shows it:
 * PagePdfDocumentReader with its default config (one Document per page) and
 * TokenTextSplitter with its default settings.
 *
 * Do NOT add cleaning, filters, metadata or custom sizes here. This is the "before"
 * number; tuning it would make the comparison meaningless.
 */
@Component
public class BaselinePipeline implements IngestionPipeline {

    @Override
    public Pipeline id() {
        return Pipeline.BASELINE;
    }

    @Override
    public List<Document> chunk(Resource pdf) {
        List<Document> pages = new PagePdfDocumentReader(pdf).get();
        return new TokenTextSplitter().apply(pages);
    }
}
