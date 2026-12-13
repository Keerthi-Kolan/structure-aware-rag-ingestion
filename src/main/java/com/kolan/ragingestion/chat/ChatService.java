package com.kolan.ragingestion.chat;

import com.kolan.ragingestion.ingestion.Pipeline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.pinecone.PineconeVectorStore;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

/** Answers questions from the chunks of one pipeline's namespace. No ingestion here. */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private static final int TOP_K = 8;                 // chunks retrieved per question
    private static final int LOG_PREVIEW_CHARS = 120;

    private static final String SYSTEM_PROMPT = """
            You are a creative and friendly tutor. Treat every user as a student
            and explain things in simple words.

            Answer ONLY using the notes below. Keep answers short.
            If the answer is not in the notes, reply exactly: "That is out of syllabus"

            Notes:
            %s

            """;

    private final PineconeVectorStore vectorStore;
    private final ChatClient chatClient;

    public ChatService(PineconeVectorStore vectorStore, ChatClient.Builder chatClientBuilder) {
        this.vectorStore = vectorStore;
        this.chatClient = chatClientBuilder.build();
    }

    public String answerUserQuery(String question, Pipeline pipeline) {
        List<Document> relevantChunks = vectorStore.similaritySearch(
                SearchRequest.builder().query(question).topK(TOP_K).build(),
                pipeline.namespace());

        logRetrieved(pipeline, relevantChunks);

        if (relevantChunks.isEmpty()) {
            return "That is out of syllabus";
        }

        String notes = relevantChunks.stream()
                .map(Document::getText)
                .collect(Collectors.joining("\n\n"));

        return chatClient.prompt()
                .system(SYSTEM_PROMPT.formatted(notes))
                .user(question)
                .call()
                .content();
    }

    /** Most "wrong answer" problems are retrieval problems, so always show what was retrieved. */
    private void logRetrieved(Pipeline pipeline, List<Document> chunks) {
        log.info("[{}] retrieved {} chunks", pipeline, chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            Document d = chunks.get(i);
            String text = d.getText() == null ? "" : d.getText().replaceAll("\\s+", " ");
            log.info("  #{} score={} {}", i + 1, d.getScore(),
                    text.substring(0, Math.min(LOG_PREVIEW_CHARS, text.length())));
        }
    }
}
