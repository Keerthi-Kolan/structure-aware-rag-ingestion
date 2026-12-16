package com.kolan.ragingestion.ingestion;

import com.kolan.ragingestion.ingestion.StructuredPipeline.FurnitureResult;
import com.kolan.ragingestion.ingestion.StructuredPipeline.Line;
import com.kolan.ragingestion.ingestion.StructuredPipeline.Page;
import org.junit.jupiter.api.Test;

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
