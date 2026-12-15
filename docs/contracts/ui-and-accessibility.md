# Contract: UI Design System, Vendored Assets, Accessibility & Keyboard Shortcuts

**Status**: Approved (`MODE: PLAN`) | **Date**: 2026-12-14 | **Spec**: [specification.md](../specification.md)

---

## 1. Vendored Browser Assets & Build-Time Verification

All client assets reside under `src/main/resources/public/vendor/` and are copied directly from the verified vendor artifacts in `repos/ai-worklog-scaleup/src/main/resources/public/vendor/` with an exact `SHA256SUMS` manifest checked during every build by Gradle task `checkVendor`:

| Library | Version | Classpath Path | Role |
|---|---|---|---|
| Bulma CSS | `1.0.4` | `/vendor/bulma/bulma.min.css` (+ `LICENSE`) | Responsive layout, navbar, tabs, cards, forms, tables, tags |
| htmx | `2.0.11` | `/vendor/htmx/htmx.min.js` (+ `LICENSE`) | Partial HTML requests (`hx-get`, `hx-post`, `hx-push-url`, `hx-swap`) |
| htmx SSE Extension | `2.2.4` | `/vendor/htmx/sse.min.js` | Persistent `/events` `EventSource` and `sse-swap` bindings |
| Bootstrap Icons | `1.13.2` | `/vendor/bootstrap-icons/bootstrap-icons.min.css` + `fonts/*.woff(2)` (+ `LICENSE`) | Crisp local vector icons (`chat-dots`, `speedometer2`, `sliders`, `cpu`, `key`, `stop-circle`, etc.) |
| Canoe CSS & JS | `1.0.0` | `/app.css`, `/canoe.js` | High-contrast palette tokens, chat/dashboard layout, shortcuts, smart auto-scroll & code-copy |

### Mandatory `<head>` & `<body>` Security Attributes
- `<html lang="en" data-theme="light">` and `<meta name="color-scheme" content="light">`
- `<meta name="htmx-config" content='{"includeIndicatorStyles":false,"allowEval":false,"allowScriptTags":false,"selfRequestsOnly":true}'>`
- `<body hx-headers='{"X-Canoe":"1"}'>`

---

## 2. High-Contrast WCAG AA Color Token Palette (`app.css`)

Every foreground/background pair MUST achieve a WCAG 2.1 relative luminance contrast ratio of **`>= 4.5:1`** (verified automatically in `UiAccessibilityContractTest`, matching `ai-worklog-scaleup` `F-10`):

| CSS Custom Property | Hex Value | Paired Surface / Ink | Minimum Contrast | Usage |
|---|---|---|---|---|
| `--cn-page` | `#eef1f4` | Ink `#1f2328` | `12.9 : 1` | Root page background |
| `--cn-card` | `#ffffff` | Ink `#1f2328` | `15.8 : 1` | Cards, sidebar, chat bubbles, navbar |
| `--cn-subtle` | `#f6f8fa` | Ink `#1f2328` | `14.8 : 1` | Table headers, code blocks, collapsible reasoning boxes |
| `--cn-text` | `#1f2328` | Surface `#ffffff` / `#eef1f4` | `>= 12.9 : 1` | Primary prose and UI labels |
| `--cn-muted` | `#3d4650` | Surface `#ffffff` / `#f6f8fa` | `>= 8.7 : 1` | Metadata, timestamps, token counters, provenance tags |
| `--cn-border` | `#d0d7de` | Structural border | n/a | Card, input (`#8c959f`), and divider borders |
| `--cn-primary` | `#0b4fb3` | White `#ffffff` | `7.3 : 1` | Primary buttons, active tab bar, user badge, focus ring |
| `--cn-primary-hover` | `#093f8f` | White `#ffffff` | `9.4 : 1` | Primary button hover |
| `--cn-primary-soft` | `#dbe9fb` | Ink `#0b3f8f` | `8.1 : 1` | Light accent tags, active chat highlight, `.htmx-settling` wash |
| `--cn-ok-bg` / `--cn-ok-fg` | `#dcf1de` / `#1b5e20` | Paired | `6.8 : 1` | `Ready` / `Measured` / `Reported` / `API key saved` badges |
| `--cn-warn-bg` / `--cn-warn-fg` | `#fdebc8` / `#5c3600` | Paired | `7.9 : 1` | `Estimated` / `Offline` / `Loading` / warning banners |
| `--cn-err-bg` / `--cn-err-fg` | `#fde4e4` / `#8e1b1b` | Paired | `6.9 : 1` | `Error` badges and error notifications |

---

## 3. Typography, Calm Updates & Layout Rules

1. **Base Font Size**: `html { font-size: 17px; }` using native system UI sans-serif stack (`-apple-system, BlinkMacSystemFont, "Segoe UI", system-ui, sans-serif`) and system monospace stack (`ui-monospace, SFMono-Regular, "Cascadia Mono", Consolas, monospace`).
2. **Tabular Numerals**: `font-variant-numeric: tabular-nums` on all telemetry metrics, speed pills, token counters, timestamps, and table numbers so digits never jitter horizontally during live updates.
3. **Reading Measure**: Assistant prose paragraphs cap line width at `78ch` while tables and `<pre><code>` blocks expand up to full bubble width with horizontal scroll when needed.
4. **Calm SSE Transitions**: `[sse-swap]` containers transition background subtly (`0.5s ease`) without spinner overlays or vertical row jumps; `@media (prefers-reduced-motion: reduce)` disables all transitions and pulse indicators.
5. **Inline SVG Sparklines (`SvgSparklines`)**: Rendered server-side as accessible `<svg role="img" aria-label="...">` elements (`viewBox="0 0 240 48"`) with a `<polyline>` stroke in `#0b4fb3` and soft `#dbe9fb` area fill — zero Canvas or third-party JS charting.

---

## 4. Keyboard Shortcuts & Client Enhancement (`canoe.js`)

`canoe.js` is a small (< 140 lines), zero-dependency strict IIFE handling only client-side ergonomics that HTML/htmx alone cannot express:

| Shortcut / Trigger | Context | Action |
|---|---|---|
| `Alt+1` | Global | Activate Tab 1 (**Chat**) |
| `Alt+2` | Global | Activate Tab 2 (**Dashboard**) |
| `Alt+3` | Global | Activate Tab 3 (**Models & Providers**) |
| `/` | Outside inputs | Focus sidebar chat search `#chat-search` |
| `n` | Outside inputs on Chat tab | Trigger `+ New Quick Chat` |
| `Enter` (without `Shift`, non-IME) | Inside chat composer `<textarea>` | Submit message form (`Shift+Enter` inserts newline; respects `event.isComposing` IME guard) |
| `Escape` | Streaming active / input focused / modal open | Blur active input, close modal drawer, or click `#btn-stop-stream` when focused on transcript |
| `[data-copy-code]` click | Assistant code block header | Copies sibling `<code>.textContent` to `navigator.clipboard` and flips label to `Copied` for 1.5 s |
| Transcript scroll tracking | `#chat-transcript` | Auto-scrolls to bottom on `htmx:sseMessage` for `msg-*-body` **only** when user is within `80 px` of bottom; otherwise reveals `#jump-bottom-pill` |

## Summary (STE)

This UI contract fixes the vendored browser files, high-contrast colors, font rules, SVG charts and keyboard shortcuts for Canoe. Every color pair meets or exceeds a 4.5 to 1 WCAG AA contrast ratio at a 17-pixel base font size. Numbers use fixed-width digits so live updates do not shift text. A small local script handles keyboard shortcuts, code copy and smart scroll on streamed answers.

**Remaining 20% (not STE100):** library, file, CSS variable and event names; the words "vendored", "luminance", "tabular", "sparklines" and "ergonomics"; the tables.

---

Created using an AI assistant. Internal only until a person has reviewed and verified it.
