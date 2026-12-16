package com.kolan.ragingestion.eval;

import com.kolan.ragingestion.eval.EvalHarness.EvalReport;
import com.kolan.ragingestion.eval.EvalHarness.QuestionResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Prints baseline vs structured retrieval scores side by side. Calls Pinecone and the
 * embedding API (one embedding per question per namespace). Does not gate on the scores.
 */
@SpringBootTest
class EvalHarnessTest {

    @Autowired
    private EvalHarness harness;

    @Test
    void runsAgainstBothNamespacesAndPrintsReport() {
        EvalReport baseline = harness.run("baseline");
        EvalReport structured = harness.run("structured");

        System.out.println();
        System.out.printf("%-6s | %-18s | %-18s%n", "q-id", "baseline hit@rank", "structured hit@rank");
        System.out.println("-------+--------------------+--------------------");
        for (int i = 0; i < baseline.perQuestion().size(); i++) {
            QuestionResult b = baseline.perQuestion().get(i);
            QuestionResult s = structured.perQuestion().get(i);
            System.out.printf("%-6s | %-18s | %-18s%n", b.id(), cell(b), cell(s));
        }
        System.out.println("-------+--------------------+--------------------");
        System.out.printf("%-6s | %-18.3f | %-18.3f%n", "R@5", baseline.recallAt5(), structured.recallAt5());
        System.out.printf("%-6s | %-18.3f | %-18.3f%n", "MRR", baseline.mrr(), structured.mrr());
        System.out.println();

        assertEquals(10, baseline.perQuestion().size());
        assertEquals(10, structured.perQuestion().size());
    }

    private static String cell(QuestionResult r) {
        return r.hit() ? "hit@" + r.hitRank() : "miss";
    }
}
