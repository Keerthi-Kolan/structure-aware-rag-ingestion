package com.kolan.ragingestion.ingestion;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Our pipeline. For Phase 0 this is the logic that used to live in ChatService,
 * moved without behaviour changes. Phases 2-5 replace it step by step.
 */
@Component
public class StructuredPipeline implements IngestionPipeline {

    private static final int CHUNK_SIZE = 100;          // tokens per chunk (~75 words)
    private static final int MIN_WORDS_PER_CHUNK = 20;  // drop headers / scraps

    private static final double FURNITURE_MIN_PAGE_RATIO = 0.60;
    private static final int    FURNITURE_MIN_PAGES      = 3;
    private static final double FURNITURE_EDGE_RATIO     = 0.08; // top / bottom 8% of the page

    private static final Logger log = LoggerFactory.getLogger(StructuredPipeline.class);

    private final TokenTextSplitter splitter =
            TokenTextSplitter.builder().withChunkSize(CHUNK_SIZE).build();

    @Override
    public Pipeline id() {
        return Pipeline.STRUCTURED;
    }

    @Override
    public List<Document> chunk(Resource pdf) {
        List<Page> pages = extractPages(pdf);

        // Fix A: drop headers / footers / page numbers that repeat at the page edges.
        FurnitureResult furniture = removeFurniture(pages);
        log.info("Page furniture on {}: matched {}/{} pages (threshold >={}%, min {} pages) -> {}",
                pdf.getFilename(), furniture.matchedPages(), pages.size(),
                Math.round(FURNITURE_MIN_PAGE_RATIO * 100), FURNITURE_MIN_PAGES,
                furniture.removed().isEmpty() ? "kept" : "removed");
        if (!furniture.removed().isEmpty()) {
            log.info("Page furniture removed (template -> pages): {}", furniture.removed());
        }

        String text = clean(joinPages(furniture.pages()));
        Document doc = new Document(text, Map.of("file_name", pdf.getFilename()));

        return splitter.apply(List.of(doc)).stream()
                .filter(chunk -> wordCount(chunk.getText()) >= MIN_WORDS_PER_CHUNK)
                .toList();
    }

    // ---------------------------------------------------------------------------------------------
    // Fix A: page furniture removal. Pure logic on plain records (no PDFBox), so it is unit-testable.
    // ---------------------------------------------------------------------------------------------

    /** One extracted line; {@code y} is the distance from the top of the page. */
    record Line(String text, float y) {}

    /** One page: its lines in reading order and its height (same unit as {@code y}). */
    record Page(List<Line> lines, float height) {}

    /**
     * @param pages        the cleaned pages
     * @param removed      template (fingerprint) -> number of pages it was removed from
     * @param matchedPages pages on which the most frequent edge-line template appears
     */
    record FurnitureResult(List<Page> pages, Map<String, Integer> removed, int matchedPages) {}

    /**
     * Removes lines that sit in the top or bottom 8% of the page and whose template
     * (digits -> '#', lowercase, whitespace collapsed) appears on at least 60% of the pages,
     * in documents of at least 3 pages.
     */
    static FurnitureResult removeFurniture(List<Page> pages) {
        // 1. Count on how many pages each edge-line template appears (each page counts once).
        Map<String, Integer> pagesPerTemplate = new LinkedHashMap<>();
        for (Page page : pages) {
            Set<String> seenOnThisPage = new HashSet<>();
            for (Line line : page.lines()) {
                if (isEdgeLine(line, page)) {
                    String template = template(line.text());
                    if (!template.isEmpty() && seenOnThisPage.add(template)) {
                        pagesPerTemplate.merge(template, 1, Integer::sum);
                    }
                }
            }
        }
        int matchedPages = pagesPerTemplate.values().stream().max(Integer::compare).orElse(0);

        // 2. Furniture = templates on >= 60% of pages, and only in documents with >= 3 pages.
        Set<String> furniture = new HashSet<>();
        if (pages.size() >= FURNITURE_MIN_PAGES) {
            pagesPerTemplate.forEach((template, count) -> {
                if ((double) count / pages.size() >= FURNITURE_MIN_PAGE_RATIO) {
                    furniture.add(template);
                }
            });
        }
        if (furniture.isEmpty()) {
            return new FurnitureResult(pages, Map.of(), matchedPages);
        }

        // 3. Drop those lines, but only where they sit at the page edge.
        Map<String, Integer> removed = new LinkedHashMap<>();
        List<Page> cleaned = new ArrayList<>(pages.size());
        for (Page page : pages) {
            List<Line> kept = new ArrayList<>();
            Set<String> removedOnThisPage = new HashSet<>();
            for (Line line : page.lines()) {
                String template = isEdgeLine(line, page) ? template(line.text()) : null;
                if (template != null && furniture.contains(template)) {
                    if (removedOnThisPage.add(template)) {
                        removed.merge(template, 1, Integer::sum);
                    }
                } else {
                    if (template == null && furniture.contains(template(line.text()))) {
                        log.info("Furniture candidate kept per-position: '{}' (y={}%, edge zone: top ≤{}%, bottom ≥{}%)",
                                line.text(), Math.round(line.y() / page.height() * 100),
                                Math.round(FURNITURE_EDGE_RATIO * 100),
                                Math.round((1 - FURNITURE_EDGE_RATIO) * 100));
                    }
                    kept.add(line);
                }
            }
            cleaned.add(new Page(List.copyOf(kept), page.height()));
        }
        return new FurnitureResult(List.copyOf(cleaned), removed, matchedPages);
    }

    /** "PLOS One |  12" -> "plos one | #". */
    static String template(String text) {
        return text.replaceAll("\\d+", "#").toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    private static boolean isEdgeLine(Line line, Page page) {
        double edge = FURNITURE_EDGE_RATIO * page.height();
        return line.y() <= edge || line.y() >= page.height() - edge;
    }

    // ---------------------------------------------------------------------------------------------
    // Extraction
    // ---------------------------------------------------------------------------------------------

    /** Reads the PDF page by page, keeping each line's vertical position. */
    private List<Page> extractPages(Resource pdf) {
        try (PDDocument document = Loader.loadPDF(pdf.getContentAsByteArray())) {
            LineRecordingStripper stripper = new LineRecordingStripper();
            stripper.getText(document); // fills stripper.pages; the returned string is not needed
            return stripper.pages;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + pdf.getFilename(), e);
        }
    }

    private static String joinPages(List<Page> pages) {
        StringBuilder sb = new StringBuilder();
        for (Page page : pages) {
            for (Line line : page.lines()) {
                sb.append(line.text()).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * A PDFTextStripper that records every line with its y position (distance from the top
     * of the page), grouped by page. Keeps only horizontal text (skips the rotated watermark).
     */
    private static final class LineRecordingStripper extends PDFTextStripper {

        final List<Page> pages = new ArrayList<>();
        private List<Line> currentLines;
        private float currentHeight;
        private final StringBuilder lineText = new StringBuilder();
        private Float lineY;

        @Override
        protected void processTextPosition(TextPosition text) {
            if (text.getDir() == 0) {
                super.processTextPosition(text);
            }
        }

        @Override
        protected void startPage(PDPage page) {
            currentLines = new ArrayList<>();
            // Same height TextPosition measures y against: the crop box, turned if the page is rotated.
            PDRectangle box = page.getCropBox();
            int rotation = page.getRotation();
            currentHeight = (rotation == 90 || rotation == 270) ? box.getWidth() : box.getHeight();
        }

        @Override
        protected void writeString(String text, List<TextPosition> textPositions) {
            if (lineY == null && !textPositions.isEmpty()) {
                lineY = textPositions.get(0).getYDirAdj();
            }
            lineText.append(text);
        }

        @Override
        protected void writeWordSeparator() {
            lineText.append(getWordSeparator());
        }

        @Override
        protected void writeLineSeparator() {
            flushLine();
        }

        @Override
        protected void endPage(PDPage page) {
            flushLine();
            pages.add(new Page(List.copyOf(currentLines), currentHeight));
        }

        private void flushLine() {
            if (lineY != null && !lineText.isEmpty()) {
                currentLines.add(new Line(lineText.toString(), lineY));
            }
            lineText.setLength(0);
            lineY = null;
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
