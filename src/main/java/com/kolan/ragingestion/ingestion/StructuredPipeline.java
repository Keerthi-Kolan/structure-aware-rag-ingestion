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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Our pipeline. For Phase 0 this is the logic that used to live in ChatService,
 * moved without behaviour changes. Phases 2-5 replace it step by step.
 */
@Component
public class StructuredPipeline implements IngestionPipeline {

    private static final int CHUNK_SIZE = 100;          // tokens per chunk (~75 words)
    private static final int MIN_WORDS_PER_CHUNK = 20;  // shorter pieces merge into the previous chunk

    private static final double FURNITURE_MIN_PAGE_RATIO = 0.60;
    private static final int    FURNITURE_MIN_PAGES      = 3;
    private static final double FURNITURE_EDGE_RATIO     = 0.08; // top / bottom 8% of the page

    private static final Logger log = LoggerFactory.getLogger(StructuredPipeline.class);

    // Fix B.3: the splitter cuts at the last '.', '?' or '!' in each 100-token window, and hard-cuts
    // only when the window has none. By default it uses a boundary only if it is past char 350,
    // which for ~400-char chunks means almost every cut was a hard cut. 0 = any boundary counts.
    private static final int MIN_CHARS_BEFORE_SENTENCE_CUT = 0;

    private final TokenTextSplitter splitter = TokenTextSplitter.builder()
            .withChunkSize(CHUNK_SIZE)
            .withMinChunkSizeChars(MIN_CHARS_BEFORE_SENTENCE_CUT)
            .build();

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

        // Fix B.2 then B.1: both run after furniture removal, so footers can't be glued to body text.
        String raw = joinPages(repairHyphens(rejoinPages(furniture.pages())));
        return chunkText(raw, Map.of("file_name", pdf.getFilename()));
    }

    /**
     * Cleans the joined page text, chunks it (fix B.3) and tags each chunk with its section (fix C).
     * Headings are found on the raw lines first, because cleaning collapses the line breaks.
     */
    List<Document> chunkText(String rawText, Map<String, Object> metadata) {
        CleanedText cleaned = cleanWithHeadings(rawText);

        // Fix D.2: split at caption markers first, so every caption starts its own chunk.
        List<Document> pieces = new ArrayList<>();
        for (String segment : splitAtCaptions(cleaned.text())) {
            pieces.addAll(splitter.apply(List.of(new Document(segment, metadata))));
        }
        List<Document> chunks = mergeShortChunks(pieces);
        return tagCaptions(tagSections(chunks, cleaned.headings(), cleaned.text()));
    }

    /** Splits into ~100-token chunks (fix B.3: sentence-boundary cuts), then merges short pieces. */
    List<Document> split(Document doc) {
        return mergeShortChunks(splitter.apply(List.of(doc)));
    }

    /** "Fig 2. ", "Figure 10. ", "Table 3. " anywhere in the text (case-sensitive). */
    private static final Pattern CAPTION_MARKER = Pattern.compile("\\b(?:Fig|Figure|Table) \\d+\\. ");

    /** Cuts the text just before every caption marker. Pieces are stripped; empty ones dropped. */
    static List<String> splitAtCaptions(String text) {
        List<String> segments = new ArrayList<>();
        Matcher marker = CAPTION_MARKER.matcher(text);
        int start = 0;
        while (marker.find()) {
            addIfNotBlank(segments, text.substring(start, marker.start()));
            start = marker.start();
        }
        addIfNotBlank(segments, text.substring(start));
        return segments;
    }

    private static void addIfNotBlank(List<String> segments, String segment) {
        if (!segment.isBlank()) {
            segments.add(segment.strip());
        }
    }

    /**
     * A chunk under 20 words is appended to the END of the previous chunk (so a short fragment
     * before a caption joins the body before it, not the caption). With no previous chunk, it is
     * kept as it is. Nothing is dropped.
     */
    static List<Document> mergeShortChunks(List<Document> chunks) {
        List<Document> merged = new ArrayList<>(chunks.size());
        for (Document chunk : chunks) {
            if (wordCount(chunk.getText()) < MIN_WORDS_PER_CHUNK && !merged.isEmpty()) {
                Document previous = merged.remove(merged.size() - 1);
                merged.add(new Document(previous.getId(),
                        previous.getText() + " " + chunk.getText(), previous.getMetadata()));
            } else {
                merged.add(chunk);
            }
        }
        return merged;
    }

    // ---------------------------------------------------------------------------------------------
    // Fix C: section detection + References tagging. Adds metadata only: chunk boundaries and the
    // chunk list stay the same (nothing is filtered here).
    // ---------------------------------------------------------------------------------------------

    private static final int MAX_HEADING_CHARS = 80;
    private static final String DEFAULT_SECTION = "body";
    private static final Set<String> KNOWN_HEADINGS = Set.of(
            "abstract", "objective", "methods", "results", "discussion", "conclusions",
            "background", "introduction", "study design", "sample and procedures", "measures",
            "data analysis", "references", "limitations", "acknowledgments",
            "author contributions", "supporting information");
    private static final Set<String> REFERENCE_SECTIONS = Set.of(
            "references", "acknowledgments", "author contributions", "supporting information");
    private static final Pattern NUMBERED_HEADING = Pattern.compile("^\\d+(\\.\\d+)*\\s+[A-Z]");

    /** A heading and where it starts in the cleaned text. {@code section} is lowercased. */
    record Heading(int offset, String section) {}

    /** The cleaned (whitespace-collapsed) text plus the headings found in it, in order. */
    record CleanedText(String text, List<Heading> headings) {}

    /**
     * Same result as {@link #clean} on the whole text, but done line by line, so each heading
     * line's start position in the cleaned text can be recorded.
     */
    static CleanedText cleanWithHeadings(String rawText) {
        StringBuilder sb = new StringBuilder();
        List<Heading> headings = new ArrayList<>();
        for (String rawLine : rawText.split("\n")) {
            String line = clean(rawLine);
            if (line.isEmpty()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            if (isHeading(line)) {
                headings.add(new Heading(sb.length(), line.toLowerCase(Locale.ROOT)));
            }
            sb.append(line);
        }
        return new CleanedText(sb.toString(), List.copyOf(headings));
    }

    /** Short line, and either a known heading starting with a capital, or "3.1 Something". */
    static boolean isHeading(String line) {
        if (line.length() > MAX_HEADING_CHARS) {
            return false;
        }
        if (NUMBERED_HEADING.matcher(line).find()) {
            return true;
        }
        return Character.isUpperCase(line.charAt(0))
                && KNOWN_HEADINGS.contains(line.toLowerCase(Locale.ROOT));
    }

    /**
     * Gives each chunk the section of the nearest heading at or before the chunk's start.
     * A chunk that only reaches a heading near its end keeps the earlier section, so body text
     * is never labelled as references. Chunks are found in the text in order, from a cursor.
     */
    static List<Document> tagSections(List<Document> chunks, List<Heading> headings, String cleanedText) {
        List<Document> tagged = new ArrayList<>(chunks.size());
        int cursor = 0;
        String section = DEFAULT_SECTION;
        for (Document chunk : chunks) {
            int start = cleanedText.indexOf(chunk.getText(), cursor);
            if (start >= 0) {                       // not found (should not happen): keep previous section
                section = sectionAt(headings, start);
                cursor = start + 1;
            }
            Map<String, Object> metadata = new HashMap<>(chunk.getMetadata());
            metadata.put("section", section);
            metadata.put("type", REFERENCE_SECTIONS.contains(section) ? "references" : "body");
            tagged.add(new Document(chunk.getId(), chunk.getText(), metadata));
        }
        return tagged;
    }

    private static String sectionAt(List<Heading> headings, int offset) {
        String section = DEFAULT_SECTION;
        for (Heading heading : headings) {
            if (heading.offset() > offset) {
                break;
            }
            section = heading.section();
        }
        return section;
    }

    // ---------------------------------------------------------------------------------------------
    // Fix D: caption tagging. Runs after fix C; metadata only, nothing is filtered.
    // ---------------------------------------------------------------------------------------------

    /** "Fig 2.", "Figure 10 ", "Table 3." at the start of the chunk (case-insensitive). */
    private static final Pattern CAPTION_START =
            Pattern.compile("^\\s*(?:fig|figure|table)\\s+\\d+[.\\s]", Pattern.CASE_INSENSITIVE);

    /**
     * Sets type="caption" on chunks that start with a figure/table caption marker. A chunk
     * already tagged "references" keeps that tag. Long chunks still count: the caption may run
     * into body text.
     */
    static List<Document> tagCaptions(List<Document> chunks) {
        List<Document> tagged = new ArrayList<>(chunks.size());
        for (Document chunk : chunks) {
            boolean isReference = "references".equals(chunk.getMetadata().get("type"));
            if (isReference || !CAPTION_START.matcher(chunk.getText()).find()) {
                tagged.add(chunk);
                continue;
            }
            Map<String, Object> metadata = new HashMap<>(chunk.getMetadata());
            metadata.put("type", "caption");
            tagged.add(new Document(chunk.getId(), chunk.getText(), metadata));
        }
        return tagged;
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
    // Fix B.2: rejoin text split across page breaks
    // ---------------------------------------------------------------------------------------------

    /**
     * Rejoins sentences cut by a page break. If page N's last line does not end with
     * '.', '?' or '!', page N+1's first line is pulled up onto page N:
     * <ul>
     *   <li>if page N ends with '-', it becomes the next line on page N, so fix B.1 sees an
     *       ordinary line-break hyphen ("work-" / "related");</li>
     *   <li>otherwise it is appended to page N's last line with a single space
     *       ("stress" + "occurs" -> "stress occurs").</li>
     * </ul>
     * Pages ending a sentence keep their break.
     */
    static List<Page> rejoinPages(List<Page> pages) {
        List<List<Line>> lines = new ArrayList<>(pages.size());
        for (Page page : pages) {
            lines.add(new ArrayList<>(page.lines()));
        }
        for (int n = 0; n + 1 < lines.size(); n++) {
            List<Line> current = lines.get(n);
            List<Line> next = lines.get(n + 1);
            int last = lastNonBlank(current);
            int first = firstNonBlank(next);
            if (last < 0 || first < 0) {
                continue;
            }
            String tail = current.get(last).text().strip();
            char end = tail.charAt(tail.length() - 1);
            if (end == '.' || end == '?' || end == '!') {
                continue;                                    // sentence ended: keep the break
            }
            Line moved = next.remove(first);
            if (end == '-') {
                current.add(last + 1, moved);                // let fix B.1 decide the hyphen
            } else {
                current.set(last, new Line(tail + " " + moved.text().strip(), current.get(last).y()));
            }
        }
        List<Page> rejoined = new ArrayList<>(pages.size());
        for (int n = 0; n < pages.size(); n++) {
            rejoined.add(new Page(List.copyOf(lines.get(n)), pages.get(n).height()));
        }
        return rejoined;
    }

    private static int lastNonBlank(List<Line> lines) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (!lines.get(i).text().isBlank()) {
                return i;
            }
        }
        return -1;
    }

    private static int firstNonBlank(List<Line> lines) {
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).text().isBlank()) {
                return i;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------------------------------------
    // Fix B.1: hyphenation repair at line breaks
    // ---------------------------------------------------------------------------------------------

    private static final Pattern REFERENCE_LINE = Pattern.compile("^\\s*\\d+\\.\\s");
    private static final Pattern EDGE_PUNCTUATION =
            Pattern.compile("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$");

    /**
     * Repairs words broken by a line-ending hyphen. The document is its own
     * dictionary: a word form seen elsewhere in the doc wins over a form seen
     * nowhere. Numbered reference lines are skipped.
     * <p>
     * The first word of the next line is moved onto the end of the current line; the rest of
     * the next line stays where it is.
     */
    static List<Page> repairHyphens(List<Page> pages) {
        Set<String> docWords = vocabulary(pages);
        List<Page> repaired = new ArrayList<>(pages.size());
        for (Page page : pages) {
            List<Line> lines = new ArrayList<>(page.lines());
            for (int i = 0; i + 1 < lines.size(); i++) {
                String current = lines.get(i).text().stripTrailing();
                String next = lines.get(i + 1).text().strip();
                if (!current.endsWith("-") || next.isEmpty() || REFERENCE_LINE.matcher(current).find()) {
                    continue;
                }
                String wordA = lastToken(current);
                wordA = wordA.substring(0, wordA.length() - 1);           // without the '-'
                if (wordA.isEmpty() || !Character.isLetterOrDigit(wordA.charAt(wordA.length() - 1))) {
                    continue;                                            // "--", " -", etc.
                }
                int space = indexOfWhitespace(next);
                String wordB = space < 0 ? next : next.substring(0, space);
                String rest = space < 0 ? "" : next.substring(space).strip();

                char first = wordB.charAt(0);
                String glued;
                if (Character.isUpperCase(first) || Character.isDigit(first)) {
                    glued = current + wordB;                             // "COVID-19", "self-Developed"
                } else if (Character.isLowerCase(first)) {
                    String a = trimPunctuation(wordA).toLowerCase(Locale.ROOT);
                    String b = trimPunctuation(wordB).toLowerCase(Locale.ROOT);
                    boolean joinedSeen = docWords.contains(a + b);
                    boolean hyphenatedSeen = docWords.contains(a + "-" + b);
                    glued = (joinedSeen && !hyphenatedSeen)
                            ? current.substring(0, current.length() - 1) + wordB   // "hospital"
                            : current + wordB;                                     // "work-related", "foo-bar"
                } else {
                    continue;                                            // next line starts with punctuation
                }

                lines.set(i, new Line(glued, lines.get(i).y()));
                if (rest.isEmpty()) {
                    lines.remove(i + 1);
                } else {
                    lines.set(i + 1, new Line(rest, lines.get(i + 1).y()));
                }
            }
            repaired.add(new Page(List.copyOf(lines), page.height()));
        }
        return repaired;
    }

    /** Every whitespace-separated token, lowercased, surrounding punctuation trimmed, inner '-' kept. */
    private static Set<String> vocabulary(List<Page> pages) {
        Set<String> words = new HashSet<>();
        for (Page page : pages) {
            for (Line line : page.lines()) {
                for (String token : line.text().split("\\s+")) {
                    String word = trimPunctuation(token).toLowerCase(Locale.ROOT);
                    if (!word.isEmpty()) {
                        words.add(word);
                    }
                }
            }
        }
        return words;
    }

    private static String trimPunctuation(String token) {
        return EDGE_PUNCTUATION.matcher(token).replaceAll("");
    }

    private static String lastToken(String line) {
        String[] tokens = line.split("\\s+");
        return tokens[tokens.length - 1];
    }

    private static int indexOfWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return i;
            }
        }
        return -1;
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

    static String joinPages(List<Page> pages) {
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
    private static String clean(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    private static int wordCount(String text) {
        return text.split("\\s+").length;
    }
}
