package com.kolan.ragingestion.eval;

import com.kolan.ragingestion.ingestion.Pipeline;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.pinecone.PineconeVectorStore;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Retrieval-only evaluation: for each test question, retrieves the top-5 chunks from a
 * Pinecone namespace and checks whether any of them contains the question's evidence text.
 * Uses the same retrieval call as ChatService (same vector store bean, same similaritySearch).
 */
@Service
public class EvalHarness {

    private static final String QUESTIONS_PATH = "eval/questions.json";
    private static final int TOP_K = 5;
    private static final int PREVIEW_CHARS = 120;

    private final PineconeVectorStore vectorStore;

    public EvalHarness(PineconeVectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    public record Question(String id, String question, String evidence, String section) {}

    /** hitRank is 1..5, or null when no top-5 chunk contains the evidence. */
    public record QuestionResult(String id, boolean hit, Integer hitRank, List<String> topChunkPreviews) {}

    public record EvalReport(String namespace, double recallAt5, double mrr, List<QuestionResult> perQuestion) {}

    public EvalReport run(String namespace) {
        List<Question> questions = loadQuestions();
        List<QuestionResult> results = new ArrayList<>(questions.size());

        int hits = 0;
        double reciprocalRankSum = 0;

        // Only the structured pipeline tags chunks with "type"; baseline chunks have no such field.
        boolean excludeReferences = Pipeline.STRUCTURED.namespace().equals(namespace);
        Filter.Expression noReferences = new FilterExpressionBuilder().ne("type", "references").build();

        for (Question q : questions) {
            SearchRequest.Builder request = SearchRequest.builder().query(q.question()).topK(TOP_K);
            if (excludeReferences) {
                request.filterExpression(noReferences);
            }
            List<Document> chunks = vectorStore.similaritySearch(request.build(), namespace);

            String evidence = normalize(q.evidence());
            Integer hitRank = null;
            List<String> previews = new ArrayList<>(chunks.size());

            for (int i = 0; i < chunks.size(); i++) {
                String text = chunks.get(i).getText() == null ? "" : chunks.get(i).getText();
                if (hitRank == null && normalize(text).contains(evidence)) {
                    hitRank = i + 1;
                }
                String flat = text.replaceAll("\\s+", " ").strip();
                previews.add(flat.substring(0, Math.min(PREVIEW_CHARS, flat.length())));
            }

            if (hitRank != null) {
                hits++;
                reciprocalRankSum += 1.0 / hitRank;
            }
            results.add(new QuestionResult(q.id(), hitRank != null, hitRank, previews));
        }

        double recallAt5 = questions.isEmpty() ? 0 : (double) hits / questions.size();
        double mrr = questions.isEmpty() ? 0 : reciprocalRankSum / questions.size();   // a miss counts as 0
        return new EvalReport(namespace, recallAt5, mrr, results);
    }

    /** Case-insensitive; '-', '–' and '—' are treated as the same; whitespace runs become one space. */
    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT)
                .replace('–', '-')   // en dash
                .replace('—', '-')   // em dash
                .replaceAll("\\s+", " ")
                .strip();
    }

    private static List<Question> loadQuestions() {
        try (InputStream in = new ClassPathResource(QUESTIONS_PATH).getInputStream()) {
            return JsonMapper.builder().build().readValue(in, new TypeReference<List<Question>>() {});
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + QUESTIONS_PATH + " from the classpath", e);
        }
    }
}
