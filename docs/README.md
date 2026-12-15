# Canoe Documentation Index

All research, innovation, governance, design, specification, contract, and implementation planning artifacts for **Canoe** (local Groovy LLM Chat, Status Dashboard & Model Launcher) reside in this directory.

## Source Brief

| Document | Purpose |
|---|---|
| [meta-prompt.md](meta-prompt.md) | Original requirements and `RESEARCH -> MODE: INNOVATE -> PLAN` workflow directive |

## Governance & Standards

| Document | Purpose |
|---|---|
| [constitution.md](constitution.md) | Seven core project principles, security boundary, modularity rules, and quality gates (v1.0.0) |
| [standards/ste100-summaries.md](standards/ste100-summaries.md) | ASD-STE100 summary standard (~80% STE100 + mandatory `Remaining 20%` disclosure) |

## Phase 1 — Research & Reverse Engineering (`MODE: RESEARCH`)

| Document | Purpose |
|---|---|
| [research/01-rea-architecture.md](research/01-rea-architecture.md) | Reverse-engineered architecture of `repos/rea` (evidence algebra, inward dependencies, owned processes) |
| [research/02-strata-architecture.md](research/02-strata-architecture.md) | Reverse-engineered architecture of `repos/strata` using REA (inference routing, 3-protocol providers, secrets, chat store, monitor, plan-execute bridge) |
| [research/03-worklog-dashboard-architecture.md](research/03-worklog-dashboard-architecture.md) | Reverse-engineered architecture of `repos/ai-worklog-scaleup` (Groovy + Javalin 6.7.0 + SQLite + Bulma + htmx + SSE, 5-layer security, Windows portability audit) |
| [research/04-initial-groovy-chat-design.md](research/04-initial-groovy-chat-design.md) | Baseline mapping of `meta-prompt.md` requirements onto Groovy + Strata + Worklog patterns |
| [research/05-findings-ledger.md](research/05-findings-ledger.md) | Consolidated REA Evidence Ledger (`EV-01`–`EV-12`) and Residual Unknowns Ledger (`UNK-01`–`UNK-04`) |
| [research/decision-log.md](research/decision-log.md) | Twenty-four dated architectural decisions (`D-01`–`D-24`) with options and rationale |

## Phase 2 — Design Innovation (`MODE: INNOVATE`)

| Document | Purpose |
|---|---|
| [innovate/01-design-innovations.md](innovate/01-design-innovations.md) | Trade-off analysis across composable meta-prompts, 20 fps SSE streaming, 3-tab shell, LM Studio `--estimate-only` launcher, 3-protocol LLM gateway, SVG sparklines, and SQLite WAL + secret vault split |

## Phase 3 — Application Design, Specification & Implementation Plan (`MODE: PLAN`)

| Document | Purpose |
|---|---|
| [design.md](design.md) | Complete system architecture, 13-package modular map, 3-tab UI wireframes, sequence diagrams, and security model |
| [specification.md](specification.md) | User stories `US1`–`US7`, edge cases, functional requirements `FR-001`–`FR-030`, key entities, and success criteria `SC-001`–`SC-008` |
| [data-model.md](data-model.md) | On-disk file layout, 9 SQLite WAL tables + `FTS5` search, model inheritance & prompt assembly formulas, and lifecycle state machine |
| [contracts/http-and-sse.md](contracts/http-and-sse.md) | Local HTTP endpoints, security headers (`421`/`403`/CSP), and SSE framing contract (`&#10;` code-newline safety) |
| [contracts/providers-and-lmstudio.md](contracts/providers-and-lmstudio.md) | Provider preset catalog (`LM Studio`, `Google`, `OpenAI`, `Anthropic`, `Kimi K3.1 Pro`, `DeepSeek`, `OpenRouter`, `Custom`), 3 wire protocols, `SecretVault`, and `lms` CLI `ProcessBuilder` contract |
| [contracts/ui-and-accessibility.md](contracts/ui-and-accessibility.md) | Vendored asset checksum rules, WCAG AA `>= 4.5:1` palette tokens, `17px` typography, inline SVG sparklines, and keyboard shortcuts |
| [plan.md](plan.md) | Comprehensive file-by-file and function-by-function technical plan, Constitution Check, risk mitigations, and 17-item `IMPLEMENTATION CHECKLIST` |
| [tasks.md](tasks.md) | Forty-six dependency-ordered tasks (`T001`–`T046`) across 9 phases with parallel `[P]` markers |
| [quickstart.md](quickstart.md) | Workstation prerequisites, build/start/status/stop commands, runtime paths, and validation scenarios `V1`–`V15` |
| [checklists/requirements.md](checklists/requirements.md) | Pre-implementation traceability and quality gate checklist |
| [verification.md](verification.md) | Post-implementation build, JUnit 4 test, WCAG AA contrast, SSE latency, HTTP p95 benchmark, and REA evidence report (`MODE: EXECUTE`) |

## Summary (STE)

This index lists every document for the Canoe project in phase order. Start with the constitution and the STE summary rules. Next read the five research files, the innovation options and the decision log. Finish with the design, specification, data model, contracts, implementation plan and task list.

**Remaining 20% (not STE100):** file, path, product and mode names; the words "governance", "innovation", "meta-prompts", "sparklines" and "traceability"; the tables.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
