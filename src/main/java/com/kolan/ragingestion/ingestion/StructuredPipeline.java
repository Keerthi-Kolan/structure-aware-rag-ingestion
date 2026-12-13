package com.kolan.ragingestion.ingestion;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;

/**
 * Our pipeline. For Phase 0 this is the logic that used to live in ChatService,
 * moved without behaviour changes. Phases 2-5 replace it step by step.
 */
@Component
public class StructuredPipeline implements IngestionPipeline {

    private static final int CHUNK_SIZE = 100;          // tokens per chunk (~75 words)
    private static final int MIN_WORDS_PER_CHUNK = 20;  // drop headers / scraps

    private final TokenTextSplitter splitter =
            TokenTextSplitter.builder().withChunkSize(CHUNK_SIZE).build();

    @Override
    public Pipeline id() {
        return Pipeline.STRUCTURED;
    }

    @Override
    public List<Document> chunk(Resource pdf) {
        String text = clean(extractText(pdf));
        Document doc = new Document(text, Map.of("file_name", pdf.getFilename()));

        return splitter.apply(List.of(doc)).stream()
                .filter(chunk -> wordCount(chunk.getText()) >= MIN_WORDS_PER_CHUNK)
                .toList();
    }

    /** Reads the whole PDF, keeping only horizontal text (skips the rotated watermark). */
    private String extractText(Resource pdf) {
        try (PDDocument document = Loader.loadPDF(pdf.getContentAsByteArray())) {
            PDFTextStripper stripper = new PDFTextStripper() {
                @Override
                protected void processTextPosition(TextPosition text) {
                    if (text.getDir() == 0) {
                        super.processTextPosition(text);
                    }
                }
            };
            return stripper.getText(document);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + pdf.getFilename(), e);
        }
    }

    /** Collapses layout whitespace. */
    private String clean(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    private int wordCount(String text) {
        return text.split("\\s+").length;
    }
}
