# Standard: STE100 Summaries

Version 1.0.0, 2026-12-14 (adapted from `repos/ai-worklog-scaleup/docs/standards/ste100-summaries.md` for Canoe).

## Purpose

This standard applies to every document summary in `docs/` and to operational summaries in Canoe. Each summary targets at least 80% ASD-STE100 Simplified Technical English compliance and ends with an explicit statement of what the remaining 20% contains.

## Rules (the 80%)

| # | Rule | Limit |
|---|---|---|
| R1 | Procedural sentence (instruction) | 20 words or fewer |
| R2 | Descriptive sentence | 25 words or fewer |
| R3 | Voice | Active voice in procedures; active voice wherever practical in descriptions |
| R4 | Tense | Simple present, simple past, or simple future only |
| R5 | Verbs | Simple approved verbs (`use, start, stop, show, find, get, keep, read, write, set, open, close, add, remove, check, send, change`) |
| R6 | One topic | One instruction or one fact per sentence |
| R7 | `-ing` forms | Avoid as verbs or nouns outside established technical terms |
| R8 | Paragraph length | 6 sentences or fewer per paragraph |
| R9 | Procedural steps | Numbered list, one action per step, expected outcome stated |
| R10 | Articles | Keep `the`, `a`, and `an`; do not omit articles |
| R11 | Consistency | One term per concept across documents |
| R12 | Warnings | Place any warning before the step to which it applies |

## The Remaining 20%

Domain terms and technical identifiers that cannot follow STE100 are permitted when required for accuracy:

- **Technical names**: product, library, protocol, CLI flag, file, path, table, class, endpoint, and color tokens.
- **Unapproved domain words**: e.g., `meta-prompt`, `telemetry`, `provenance`, `sparkline`, `preflight`, `loopback`.
- **Structured elements**: Markdown tables, diagrams, and inline identifiers.

## Mandatory Disclosure Line

Every summary MUST conclude with:

`**Remaining 20% (not STE100):** <specific categories and unapproved words present in that summary>.`

## Automated Checker

Canoe includes `canoe.ste.SteChecker` to evaluate sentence length, passive-voice patterns, non-technical `-ing` words, and words of 14+ characters, returning the STE percentage and the candidate list for the remaining-20% disclosure.

## Summary (STE)

This standard defines the text rules for every summary in Canoe. Summaries use short active sentences and simple words. Each summary ends with one line that lists all non-standard words and technical names. A local Groovy checker measures the STE score.

**Remaining 20% (not STE100):** rule identifiers and limits in the table; the words "checker", "compliance" and "disclosure"; the table cells.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
