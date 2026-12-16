## Evaluation

A small harness scores both pipelines on 10 questions written by hand against
one PLOS research article. Each question has a short evidence phrase pulled
from the paper; a chunk counts as a hit if it contains that phrase
(case-insensitive, dash and whitespace normalised).

Questions live at src/test/resources/eval/questions.json. Two metrics are
reported: Recall@5 (fraction of questions whose correct chunk is in the top-5
retrieved) and MRR (mean reciprocal rank over all questions, misses scored
as zero).

First run, same embedder and the same question set:

```
                    baseline    structured
Recall@5              0.40         0.70
MRR                   0.12         0.63
```

Three questions missed on both pipelines (q01, q07, q08). All three ask
about long, dense paragraphs, which sentence-boundary chunking (next fix)
should help with.

Ten questions is a starting point, not a final number. The plan is to grow
to 30 on this paper plus 20 on a second paper that was not touched during
development, before any formal claim.

Run it:

    ./mvnw test -Dtest=EvalHarnessTest       # macOS, Linux
    .\mvnw.cmd test -Dtest=EvalHarnessTest   # Windows
