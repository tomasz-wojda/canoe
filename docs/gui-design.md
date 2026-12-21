# Canoe — GUI design review

> **Phase 1 complete.** UI01–UI03 passed local Chrome checks at six widths.
> Sections 1–6 preserve the original review and pre-fix screenshots.
> See [Phase 1 results](#7-phase-1-results) for current behaviour.

**Overall assessment: 7/10.** Canoe has a solid foundation for a technical desktop application. I would keep the existing design and focus on usability, visual hierarchy and responsive behaviour.

I reviewed the running application in Chrome at 1366, 1024 and 390 pixels wide.

## 1. What works well

- Clear three-tab navigation.
- Consistent colours, typography and icons.
- Familiar chat workspace layout.
- Useful dashboard with transparent performance metrics.
- Logical separation of local and cloud providers.
- Good foundation for keyboard accessibility.

## 2. Identified gaps

| ID | Priority | Issue | Recommended improvement |
|---|---|---|---|
| UI01 | 🔴 High | Provider controls overlap at desktop resolution | Allow header controls to wrap naturally. |
| UI02 | 🔴 High | Horizontal overflow on smaller screens | Improve responsive grids and container sizing. |
| UI03 | 🔴 High | Send button falls outside the mobile viewport | Make the composer responsive. |
| UI04 | 🟠 Medium | Chat header contains too many competing controls | Group secondary actions into an overflow menu. |
| UI05 | 🟠 Medium | Stop button visible when idle | Show it only during generation. |
| UI06 | 🟠 Medium | Model configuration feels overwhelming | Collapse advanced settings by default. |
| UI07 | 🟠 Medium | Repeated and redundant information | Simplify labels and status messages. |
| UI08 | 🟠 Medium | Large empty areas in new chats | Provide a concise, actionable welcome state. |
| UI09 | 🟡 Low | Inconsistent spacing between controls | Standardise spacing and alignment. |
| UI10 | 🟡 Low | Dashboard repeats unavailable statuses | Use a simpler empty-state presentation. |

## 3. Visual evidence

### Chat

![Current chat layout](gui-design/active1366.png)

The workspace is familiar and readable. However, secondary actions compete with the conversation, and the composer occupies considerable vertical space.

### Models & Providers

![Current provider layout](gui-design/models1366.png)

**This screen needs the most attention.** Configure Endpoint overlaps the adjacent panel, and Add API Provider is partially clipped.

### Dashboard

![Current dashboard layout](gui-design/dashboard1366.png)

Probably the strongest screen. The card layout is effective, although repeated unavailable indicators create unnecessary visual noise.

## 4. Responsive behaviour

I measured actual page widths in Chrome.

| Screen | Available width | Required width | Result |
|---|---:|---:|---|
| Chat | 1366px | 1366px | ✅ |
| Models | 1366px | 1393px | ❌ |
| Chat | 1024px | 1335px | ❌ |
| Models | 1024px | 1222px | ❌ |
| Chat | 390px | 980px | ❌ |
| Dashboard | 390px | 595px | ❌ |

This also affects desktop users with smaller windows or increased browser zoom.

## 5. Recommended improvement plan

| Phase | Scope | Risk |
|---|---|---|
| 1 — Layout corrections | UI01–UI03 | Low |
| 2 — Usability refinements | UI04–UI07 | Low–Medium |
| 3 — Visual polish | UI08–UI10 | Low |
| 4 — Regression testing | Responsive layouts, keyboard navigation, accessibility and screenshots | Low |

## 6. What I would preserve

- Existing colour palette and branding.
- Bulma CSS framework.
- HTMX architecture.
- Three-tab navigation.
- Chat sidebar.
- Dashboard cards.
- Existing application functionality.

**My recommendation is an incremental GUI refinement.** Fix the layout defects first, reduce visual clutter second, and preserve the existing user experience throughout.

No application code was changed. Paid-provider testing remains paused.

## 7. Phase 1 results

| Finding | Change | Verified behaviour |
|---|---|---|
| UI01 | Provider actions wrap within their panels. Narrow screens show the model identifier above its settings. | Header buttons stay inside their panel and clear of headings and one another. Unload fits on the 390px display. |
| UI02 | Grid columns shrink to fit the available space. Long names and badges wrap. | Chat, Dashboard and Models & Providers fit the page without horizontal scrolling. Wide data tables and code blocks can still scroll internally. |
| UI03 | The stacked chat layout brings the composer into view when a chat opens from the sidebar. | The input and Send button are reachable together. Send is visible immediately after opening a quick chat at 390 × 844. |

### Responsive regression coverage

The [Chrome smoke test](../src/test/browser/smoke.cjs) checks Dashboard,
Models & Providers, empty Chat, the active composer and a restored
transcript. It uses a long model ID and checks control positions and
whether another element covers the input or Send button.

| Viewport widths (CSS pixels) | Local Chrome result |
|---|---|
| 320, 390, 768, 1024, 1366, 1920 | All five states passed at every width |

The original 390px Dashboard measured 595px wide before the fix. The
new test reproduced this failure before the layout changes. Three
consecutive runs passed on Windows in headless Chrome 159.0.8154.108.
These checks use resized desktop Chrome. Physical devices and mobile
keyboards remain untested.

Follow the [browser setup instructions](verification.md#repeat-the-checks)
and run the following from the repository root in Windows CMD.

```cmd
gradlew.bat installDist
node src/test/browser/smoke.cjs
```

UI04–UI10 remain open. Phase 4 can build on these checks with visual
comparisons and broader keyboard and accessibility coverage.

### UI01–UI03 follow-up — 320px layout with wider fonts

Both Ubuntu jobs in the [original Phase 1 CI run](https://github.com/tomasz-wojda/canoe/actions/runs/50698114508)
measured a 344px Models page at a 320px viewport. Windows Chrome
with DejaVu Sans reproduced that width. The Estimate Resources
button extended past the right edge. Fetch Available Models also
extended past the left edge without increasing the page width.

Launcher and provider buttons now wrap their labels and grow in
height within their panels. The chat composer reserves the full
Send button width and gives the remaining space to the textarea.
The browser suite retains all original assertions and checks visible
buttons in both model panels for overflow and clipped labels.

With the fix, the Models page measured 320px at a 320px viewport.
The full smoke test passed at all six widths in Windows Chrome
159.0.8154.108 with both the default font and a temporary DejaVu Sans
override. The hosted Ubuntu jobs provide the native Linux check.
