package com.kolan.ragingestion.ingestion;

import com.kolan.ragingestion.ingestion.StructuredPipeline.FurnitureResult;
import com.kolan.ragingestion.ingestion.StructuredPipeline.Line;
import com.kolan.ragingestion.ingestion.StructuredPipeline.Page;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for fix A (page furniture removal) on hand-built pages: no PDF files, no Spring. */
class StructuredPipelineTest {

    private static final float HEIGHT = 800f;   // edge zones: y <= 64 and y >= 736
    private static final float MIDDLE = 400f;
    private static final float BOTTOM = 780f;

    @Test
    void furnitureRemovedWhenAboveThreshold() {
        List<Page> pages = pages(18, 18);

        FurnitureResult result = StructuredPipeline.removeFurniture(pages);

        assertEquals(Map.of("plos one | #", 18), result.removed());
        for (Page page : result.pages()) {
            assertFalse(hasBanner(page), "banner should be removed");
            assertEquals(1, page.lines().size(), "body line must survive");
        }
    }

    @Test
    void furnitureKeptWhenPageCountTooLow() {
        List<Page> pages = pages(2, 2);   // ratio 1.0, but only 2 pages

        FurnitureResult result = StructuredPipeline.removeFurniture(pages);

        assertTrue(result.removed().isEmpty());
        assertEquals(pages, result.pages());
    }

    @Test
    void furnitureKeptWhenRatioTooLow() {
        List<Page> pages = pages(10, 5);  // 50% < 60%

        FurnitureResult result = StructuredPipeline.removeFurniture(pages);

        assertTrue(result.removed().isEmpty());
        assertEquals(pages, result.pages());
        assertEquals(5, result.pages().stream().filter(StructuredPipelineTest::hasBanner).count());
    }

    // --- fix B.1: hyphenation repair ---------------------------------------------------------

    @Test
    void hyphenJoinedWhenJoinedFormSeen() {
        List<String> out = repair("patients in the hospi-\ntal ward\nThe hospital was full.");

        assertEquals("patients in the hospital", out.get(0));
        assertFalse(String.join("\n", out).contains("hospi-"));
    }

    @Test
    void hyphenKeptWhenCompoundSeen() {
        List<String> out = repair("high work-\nrelated stress\nOther work-related factors.");

        assertEquals("high work-related", out.get(0));
    }

    @Test
    void hyphenKeptWhenNeitherFormSeen() {
        List<String> out = repair("the foo-\nbar value\nNothing else here.");

        assertEquals("the foo-bar", out.get(0));
    }

    @Test
    void hyphenKeptBeforeUppercase() {
        List<String> out = repair("using self-\nDeveloped tools");

        assertEquals("using self-Developed", out.get(0));
    }

    @Test
    void hyphenKeptBeforeDigit() {
        List<String> out = repair("during COVID-\n19 lockdowns");

        assertEquals("during COVID-19", out.get(0));
    }

    @Test
    void referenceLineSkipped() {
        String input = "1. Getie A, burn-\nout in nurses. doi:10.1/x\nBurnout is common; burnout rises.";

        assertEquals(input, String.join("\n", repair(input)));
    }

    // --- fix B.2: rejoin across page breaks --------------------------------------------------

    @Test
    void rejoinWhenNoSentenceEnd() {
        String text = stitch(
                List.of("Nurses report that", "stress"),
                List.of("occurs in every shift."));

        assertTrue(text.contains("stress occurs"), text);
    }

    @Test
    void noRejoinAfterPeriod() {
        String text = stitch(
                List.of("This is done."),
                List.of("Next we measure it."));

        assertTrue(text.contains("This is done.\nNext"), text);
    }

    @Test
    void rejoinThenHyphenRepairJoinsWord() {
        String text = stitch(
                List.of("Other work-related factors matter.", "Nurses reported high work-"),
                List.of("related stress levels."));

        assertTrue(text.contains("high work-related"), text);
        assertFalse(text.contains("work- related"), text);
    }

    // --- fix B.3: sentence-boundary chunking -------------------------------------------------

    @Test
    void chunksEndAtSentenceBoundaries() {
        StringBuilder text = new StringBuilder();
        for (int i = 1; i <= 40; i++) {
            text.append("Sentence ").append(i)
                .append(" describes one short finding about hospital staff and their shifts. ");
        }

        List<String> chunks = split(text.toString());

        assertTrue(chunks.size() > 1, "input should need several chunks");
        for (String chunk : chunks) {
            assertTrue(endsAtSentenceEnd(chunk), "chunk does not end at a sentence: " + chunk);
        }
    }

    @Test
    void hardCutWhenSingleSentenceExceedsCap() {
        String sentence = "the cat sat on the mat and ".repeat(30).strip() + ".";   // ~210 tokens, one '.'

        List<String> chunks = split(sentence);

        assertTrue(chunks.size() >= 2, "a sentence over the cap must be split");
        assertFalse(endsAtSentenceEnd(chunks.get(0)), "first chunk must be a hard cut: " + chunks.get(0));
    }

    private static List<String> split(String text) {
        return new StructuredPipeline().split(new Document(text)).stream().map(Document::getText).toList();
    }

    private static boolean endsAtSentenceEnd(String chunk) {
        String s = chunk.stripTrailing();
        char last = s.charAt(s.length() - 1);
        return last == '.' || last == '?' || last == '!';
    }

    // --- fix C: section detection + References tagging -----------------------------------------

    @Test
    void chunksGetSectionMetadata() {
        String raw = "Methods\n" + sentences("Methods sentence", 15) + "\n"
                + "Results\n" + sentences("Results sentence", 15);

        List<Document> chunks = chunkText(raw);

        assertTrue(chunks.size() >= 2, "input should need several chunks");
        assertEquals("methods", chunks.get(0).getMetadata().get("section"));
        assertEquals("results", chunks.get(chunks.size() - 1).getMetadata().get("section"));
        for (Document chunk : chunks) {
            String expected = chunk.getText().startsWith("Methods") ? "methods" : "results";
            assertEquals(expected, chunk.getMetadata().get("section"), chunk.getText());
        }
    }

    @Test
    void referencesChunksAreTagged() {
        StringBuilder citations = new StringBuilder();
        for (int i = 1; i <= 20; i++) {
            citations.append(i).append(". Smith J, Brown K. Work stress in hospital nurses. ")
                     .append("J Occup Health. 2020;12:345-56.\n");
        }
        String raw = "Discussion\n" + sentences("Discussion sentence", 10) + "\n"
                + "References\n" + citations;

        List<Document> chunks = chunkText(raw);

        List<Document> citationOnly = chunks.stream()
                .filter(c -> !c.getText().contains("Discussion")).toList();
        assertFalse(citationOnly.isEmpty(), "expected chunks made only of citations");
        for (Document chunk : citationOnly) {
            assertEquals("references", chunk.getMetadata().get("section"), chunk.getText());
            assertEquals("references", chunk.getMetadata().get("type"), chunk.getText());
        }
        assertEquals("body", chunks.get(0).getMetadata().get("type"));
    }

    @Test
    void bodyIsDefaultWhenNoHeading() {
        List<Document> chunks = chunkText(sentences("Plain sentence", 20));

        assertFalse(chunks.isEmpty());
        for (Document chunk : chunks) {
            assertEquals("body", chunk.getMetadata().get("section"));
            assertEquals("body", chunk.getMetadata().get("type"));
        }
    }

    // --- fix D: caption tagging ----------------------------------------------------------------

    @Test
    void figureCaptionTagged() {
        List<Document> chunks = chunkText(
                "Fig 2. Intention to Leave across groups. " + sentences("Caption sentence", 3));

        assertEquals("caption", chunks.get(0).getMetadata().get("type"), chunks.get(0).getText());
    }

    @Test
    void tableCaptionTagged() {
        List<Document> chunks = chunkText(
                "Table 3. Working conditions, job stress and mental health by group. "
                        + sentences("Caption sentence", 3));

        assertEquals("caption", chunks.get(0).getMetadata().get("type"), chunks.get(0).getText());
    }

    @Test
    void referencesWinsOverCaption() {
        Document citation = new Document("Fig 1. in Smith J, Brown K. Work stress in hospital nurses. 2020.",
                Map.of("section", "references", "type", "references"));

        List<Document> tagged = StructuredPipeline.tagCaptions(List.of(citation));

        assertEquals("references", tagged.get(0).getMetadata().get("type"));
    }

    // --- fix D.2: split at captions before chunking --------------------------------------------

    /** Body, a mid-text caption, more body. Each part has 20+ words so none is merged away. */
    private static final String MID_TEXT_CAPTION = sentences("Body sentence", 3)
            + " Fig 2. Intention to Leave across groups. " + sentences("More body", 3);

    @Test
    void captionSplitsCreateChunkBoundary() {
        List<Document> chunks = chunkText(MID_TEXT_CAPTION);

        assertTrue(chunks.stream().anyMatch(c -> c.getText().startsWith("Fig 2.")),
                "no chunk starts with the caption: " + chunks.stream().map(Document::getText).toList());
    }

    @Test
    void captionChunkTagged() {
        Document caption = chunkText(MID_TEXT_CAPTION).stream()
                .filter(c -> c.getText().startsWith("Fig 2.")).findFirst().orElseThrow();

        assertEquals("caption", caption.getMetadata().get("type"));
    }

    @Test
    void shortPieceMergesIntoPreviousChunk() {
        String raw = sentences("Body sentence", 3)
                + " Table 1. Short caption. "                       // under 20 words
                + "Fig 2. Intention to Leave across groups. " + sentences("More body", 3);

        List<Document> chunks = chunkText(raw);

        assertTrue(chunks.get(0).getText().endsWith("Table 1. Short caption."), chunks.get(0).getText());
        assertTrue(chunks.get(1).getText().startsWith("Fig 2."), chunks.get(1).getText());
        assertEquals("body", chunks.get(0).getMetadata().get("type"));
    }

    private static List<Document> chunkText(String raw) {
        return new StructuredPipeline().chunkText(raw, Map.of());
    }

    /** {@code count} sentences on ONE line (too long to look like a heading). */
    private static String sentences(String prefix, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= count; i++) {
            sb.append(prefix).append(' ').append(i)
              .append(" reports one short finding about hospital staff and their shifts. ");
        }
        return sb.toString().strip();
    }

    /** Builds one page per list (mid-page positions), then runs B.2, B.1 and the page join. */
    @SafeVarargs
    private static String stitch(List<String>... pageTexts) {
        List<Page> pages = new ArrayList<>();
        for (List<String> pageText : pageTexts) {
            List<Line> lines = new ArrayList<>();
            float y = 300f;
            for (String line : pageText) {
                lines.add(new Line(line, y));
                y += 12f;
            }
            pages.add(new Page(List.copyOf(lines), HEIGHT));
        }
        return StructuredPipeline.joinPages(
                StructuredPipeline.repairHyphens(StructuredPipeline.rejoinPages(pages)));
    }

    /** Puts each "\n"-separated line on one page (mid-page positions), repairs, returns the lines. */
    private static List<String> repair(String text) {
        List<Line> lines = new ArrayList<>();
        float y = 300f;
        for (String line : text.split("\n")) {
            lines.add(new Line(line, y));
            y += 12f;
        }
        Page page = new Page(List.copyOf(lines), HEIGHT);
        return StructuredPipeline.repairHyphens(List.of(page)).get(0).lines().stream()
                .map(Line::text).toList();
    }

    /** {@code total} pages, each with a body line; the first {@code withBanner} also get a footer banner. */
    private static List<Page> pages(int total, int withBanner) {
        List<Page> pages = new ArrayList<>();
        for (int i = 1; i <= total; i++) {
            List<Line> lines = new ArrayList<>();
            lines.add(new Line("Body text of page " + i, MIDDLE));
            if (i <= withBanner) {
                lines.add(new Line("PLOS One |  " + i, BOTTOM));   // page number changes per page
            }
            pages.add(new Page(List.copyOf(lines), HEIGHT));
        }
        return pages;
    }

    private static boolean hasBanner(Page page) {
        return page.lines().stream().anyMatch(l -> l.text().startsWith("PLOS One"));
    }
}
