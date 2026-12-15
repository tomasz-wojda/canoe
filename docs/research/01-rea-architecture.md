# Research: REA (Reverse Engineer Anything) Architecture

Repository: `repos/rea` (npm package `rea-agents` 7.0.0, MIT). Mode: RESEARCH. Facts carry a class: **O** = observed in a file, **D** = derived from observed facts, **I** = inferred, **U** = unknown.

## 1. Purpose and role in this project

| # | Fact | Class | Source |
|---|---|---|---|
| R-01 | REA is a local-only reverse-engineering tool with one CLI and one MCP server that share workflows. | O | `repos/rea/AGENTS.md:5`, `README.md:36-39` |
| R-02 | The REA skill says: for analysis of a complete source repository, use normal repository tools; do not run REA readiness or provider commands. | O | `.agents/skills/reverse-engineer-anything/SKILL.md:10-14` |
| R-03 | `repos/strata` and `repos/ai-worklog-scaleup` are complete source trees. Per R-02, REA is used here as a **method** (evidence classes, ledgers, ownership rules), not as a binary-analysis engine. | D | R-02, directory listings |
| R-04 | REA is not installed: no `node_modules`, no `dist`, no `rea` on `PATH`. Node.js v24.13.1 and npm 11.8.0 are present. | O | workspace probe 2026-12-14 |
| R-05 | `rea analyze-javascript-application <dir> --json` can analyze a JS tree without MCP or a native engine. It is available as an optional verification step for `strata/app/host`, not required. | O | `SKILL.md:62-78` |

## 2. Layered architecture

| # | Fact | Class | Source |
|---|---|---|---|
| R-10 | Dependencies flow inward: domain semantics and contracts → provider adapters → shared application workflows → CLI/MCP adapters. Engine protocols stay out of domain/application layers. | O | `AGENTS.md:23` |
| R-11 | `src/` has one folder per concern: `domain/`, `application/`, `composition/` (wiring), `process/` (supervision), `providers/`, `cli/`, `server/`, plus one folder per target format (`ghidra/`, `ida/`, `javascript/`, `electron/`, `wasm/` …). | O | `src/` listing |
| R-12 | Composition (wiring of concrete adapters) is isolated in `src/composition/`. | O | `AGENTS.md:23` |
| R-13 | Each interpretation and resource has one owner; consumers use the owner's parsed facts and do not re-parse raw input. | O | `AGENTS.md:25` |
| R-14 | Expected failures use a tagged error algebra and `Result`; unknown boundary values are parsed once at the owning boundary. | O | `AGENTS.md:33,39` |

```mermaid
flowchart LR
  D["domain: schemas, evidence, unknowns"] --> P["providers: engine adapters"]
  P --> A["application: workflows"]
  A --> C["cli / server (MCP)"]
  X["composition: wiring"] -.-> C
  PR["process: owned child processes"] -.-> P
```

## 3. Evidence algebra (method reused in Canoe)

| # | Fact | Class | Source |
|---|---|---|---|
| R-20 | Every conclusion separates observations, derivations, inferences and unknowns. | O | `AGENTS.md:5`, `SKILL.md:498-501` |
| R-21 | Completion statuses: `pass`, `fail`, `unsupported`, `truncated`, `unknown`. A ledger is `complete` only when `pass == total`; `unknown/unsupported/truncated` never count as pass. | O | `src/domain/evidenceCompletionLedger.ts:15-21,62-78` |
| R-22 | Residual unknown record: `status ∈ {open, investigating, blocked, contradicted, resolved}`, `severity ∈ {low, medium, high, critical}`, `revision` + `previous_revision_digest` (optimistic concurrency), `resolution` only when resolved, `contradicted` requires contradicting evidence. | O | `src/domain/residualUnknown.ts:80-120,129-200` |
| R-23 | Unknown IDs are stable digests of `(domain, normalized question, scope_digest)`. | O | `residualUnknown.ts:23-39` |
| R-24 | Admission limits refuse work for real constraints; delivery budgets only size inline output and keep the full result retrievable. | O | `AGENTS.md:76` |
| R-25 | Agent-token cost is optimization priority 1, analysis time 2, CPU/memory 3. | O | `AGENTS.md:47-51` |

## 4. Process supervision

| # | Fact | Class | Source |
|---|---|---|---|
| R-30 | `src/process/` holds ~80 modules: `OwnedCommand`, `OwnedLease`, `ProcessOwnership*`, `ProviderDeadline`, `TokenOwnedTermination`, `WindowsOwnedProcess`, `BoundedOutputExcerpt`. | O | `src/process/` listing |
| R-31 | A PID and executable path alone do not prove ownership after exit or PID reuse; ownership uses a run token checked across identity reads before any signal. | O | `AGENTS.md:25`, `src/process/ProcessOwnership.ts:41-78,97-130` |
| R-32 | Output from child processes is bounded (`BoundedOutputExcerpt`, `ExecFileBoundedOutput`). | O | file names in `src/process/` |
| R-33 | Configuration changes must be additive and idempotent, with backups; setup shows planned changes and needs approval before writes. | O | `AGENTS.md:17` |
| R-34 | Credentials and explicitly sensitive values are redacted; secrecy is not inferred from names. | O | `AGENTS.md:19` |

## 5. Transfer to Canoe

| REA rule | Canoe use |
|---|---|
| R-21 completion statuses | Dashboard metrics carry `source ∈ {measured, reported, estimated, unavailable}`; unavailable never shows as 0. |
| R-22 unknown ledger | `docs/research/05-findings-ledger.md` residual unknowns with status. |
| R-13 single owner | One `ProviderAdapter` per protocol owns SSE parsing; one `LmStudioCli` owns `lms` invocation and JSON parsing. |
| R-31/R-32 owned processes | `lms` calls use `ProcessBuilder` argument lists, timeouts, bounded output; Canoe never kills processes it did not start. |
| R-33 plan then apply | Model load/unload uses a plan step and an apply step (also seen in Strata, see `02-strata-architecture.md` S-60). |
| R-34 redaction | API keys never leave the host; logs redact `Authorization`, `x-api-key`, `api_key`. |

## Summary (STE)

REA is a local tool that finds how software works. Its skill tells agents to read source code directly when the full source exists. Both target repositories have full source, so this project uses the REA method and not the REA engines. The method keeps observed, derived, inferred and unknown facts apart. Unknown or skipped checks never count as passed. Each resource has one owner, and child processes are bounded and owned.

**Remaining 20% (not STE100):** product, file and type names; the words "reverse-engineering", "algebra", "ledger", "supervision", "digest" and "provenance"; the tables and the diagram.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
