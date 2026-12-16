# Structure-Aware RAG Ingestion

A Spring-Boot ingestion pipeline that cleans and structures real-world PDFs
before indexing them in Pinecone, with a small harness that scores it
against a plain-chunking baseline on hand-written questions.

Baseline is PDFBox + Spring AI's token splitter on the raw text, no cleaning.
Structured is a sequence of small fixes, each shipped with unit tests:

- **A** removes repeating page headers, footers and numbering.
- **B.1** repairs hyphens broken at line ends using the document's own vocabulary.
- **B.2** rejoins sentences split across page breaks.
- **B.3** chunks at sentence boundaries.
- **C** tags each chunk with its section; retrieval excludes `references`.
- **D** pre-splits text at figure and table captions so they get their own chunks.

Results are being validated under a tighter evaluation protocol (normalized
substring matching, per-fix ablation, held-out second paper). Numbers will
go in once the methodology is settled.

## Limitations

- Current eval is small and drawn from the same paper the fixes were developed on.
- Ground truth is substring match on an evidence phrase; it rewards finding the right chunk, not the generated answer.
- Tables are indexed as text, not structured rows (fix E).
- One embedder (Gemini), one vector store (Pinecone), one language.
- The PDF is gitignored; drop any PLOS-style paper into `src/main/resources/knowledge/`.

## Run

Requires JDK 21, Pinecone and Gemini API keys, a PDF in the knowledge folder.

```
./mvnw spring-boot:run
curl "http://localhost:8080/api/ingest?pipeline=baseline"
curl "http://localhost:8080/api/ingest?pipeline=structured"
./mvnw test -Dtest=EvalHarnessTest
```

## Code

| Path                               | What it does                    |
| ---------------------------------- | ------------------------------- |
| ingestion/BaselinePipeline.java    | Token splitter, no cleaning     |
| ingestion/StructuredPipeline.java  | Fixes A, B.1-3, C, D            |
| ingestion/IngestionService.java    | Clear namespace, batch, upsert  |
| chat/ChatService.java              | Retrieval with reference filter |
| eval/EvalHarness.java              | Scores one namespace            |
| eval/EvalHarnessTest.java          | Prints the comparison table     |