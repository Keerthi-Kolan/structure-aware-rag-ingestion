package com.kolan.ragingestion;

import jakarta.annotation.PostConstruct;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private static final int CHUNK_SIZE = 100;          // tokens per chunk (~75 words)
    private static final int TOP_K = 8;                 // chunks retrieved per question
    private static final int MIN_WORDS_PER_CHUNK = 20;  // drop headers / scraps

    private static final String SYSTEM_PROMPT = """
            You are a creative and friendly tutor. Treat every user as a student
            and explain things in simple words.

            Answer ONLY using the notes below. Keep answers short.
            If the answer is not in the notes, reply exactly: "That is out of syllabus"

            Notes:
            %s
            
            """;

    private final VectorStore vectorStore;
    private final ChatClient chatClient;
    private final TokenTextSplitter splitter =
            TokenTextSplitter.builder().withChunkSize(CHUNK_SIZE).build();

    @Value("classpath*:knowledge/*.pdf")
    private Resource[] tutorialNotes;

    public ChatService(VectorStore vectorStore, ChatClient.Builder chatClientBuilder) {
        this.vectorStore = vectorStore;
        this.chatClient = chatClientBuilder.build();
    }

    // ---------- Loading (runs once at startup) ----------

    @PostConstruct
    public void loadKnowledgeBase() {
        if (isAlreadyLoaded()) {
            log.info("Knowledge base already loaded - skipping.");
            return;
        }
        List<Document> chunks = Arrays.stream(tutorialNotes)
                .flatMap(pdf -> toChunks(pdf).stream())
                .toList();

        vectorStore.add(chunks);
        log.info("Loaded {} chunks into the vector store.", chunks.size());
    }

    private boolean isAlreadyLoaded() {
        return !vectorStore.similaritySearch(
                SearchRequest.builder().query("test").topK(1).build()).isEmpty();
    }

    private List<Document> toChunks(Resource pdf) {
        String text = clean(extractText(pdf));
        log.info("Sample: {}", text.substring(0, Math.min(300, text.length())));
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

    private String clean(String text) {
        return text
                .replaceAll("\\s+", " ")                                // collapse layout spaces// remove repeated page header
                .replaceAll("\\s+", " ")                                // tidy spaces left behind
                .trim();
    }

    private int wordCount(String text) {
        return text.split("\\s+").length;
    }

    // ---------- Answering ----------

    public String answerUserQuery(String question) {
        List<Document> relevantChunks = vectorStore.similaritySearch(
                SearchRequest.builder().query(question).topK(TOP_K).build());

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
}