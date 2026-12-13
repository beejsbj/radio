# Cockpit Radio — Visual Design Directions (T-209)

**Provisional pick:** see [PICK.md](PICK.md) (Studio Lavender with Night Cockpit as its dark theme; Burooj re-picks).

Three visual directions for **Cockpit Radio** ("CP Radio") on Burooj's Samsung S23+ (`412 × 915` dp CSS viewport rendered at `2.625×` density → `1082 × 2402` px), covering the four core screens from [T-206](https://github.com/beejsbj/cockpit-radio): **Bot list**, **Conversation**, **Call screen**, and **Feel page**.

All copy and labels follow `GLOSSARY.md` (*bot*, *call*, *gate*, *cue*, *live mode*, *direct mode*, *hand-off*, *Hermes*, *voice message*, *judge*).

---

## Direction 1 — Studio Lavender (`01-studio-lavender/`)

**Rationale:** A calm, editorial daylight direction built directly on Threebot's warm-cool lavender surfaces (`#F9F8FD` / `#F2F0FB`) and royal-violet accent (`#4F46C8` / `#A97EFE`), paired with Material 3 Expressive's soft `24dp`–`32dp` container radii, emphasized bold headings, and clean tonal hierarchy. Inspired by OpenBot's effortless thumb-reachability, search and the primary `"Call Otto"` pill sit at the bottom edge of the Bot list rather than the top, while pinned bots sit in a compact 4-up shelf with cutout status badges below a single `"Needs attention"` banner. In Conversation and Call, generous whitespace and crisp `#1B1830` ink keep Markdown tables, working tool lines, Yes/No approvals, and live transcripts scannable at a glance in bright daylight without feeling busy.

| Bot list | Conversation | Call screen | Feel page |
|---|---|---|---|
| ![Studio Lavender Bot List](./01-studio-lavender/01-bot-list.png) | ![Studio Lavender Conversation](./01-studio-lavender/02-conversation.png) | ![Studio Lavender Call](./01-studio-lavender/03-call.png) | ![Studio Lavender Feel](./01-studio-lavender/04-feel.png) |

- Sources: [01-bot-list.html](./01-studio-lavender/01-bot-list.html) · [02-conversation.html](./01-studio-lavender/02-conversation.html) · [03-call.html](./01-studio-lavender/03-call.html) · [04-feel.html](./01-studio-lavender/04-feel.html)

---

## Direction 2 — Expressive Pulse (`02-expressive-pulse/`)

**Rationale:** A bold, kinetic Material 3 Expressive direction that pairs deep plum-indigo hero stages (`#221749`) with bright porcelain surfaces (`#FAF7FF`), asymmetrical connected split-buttons (`border-radius` morphing between `18dp` and `6dp`), and a dark floating bottom pill toolbar. Active and pinned bots get tinted M3 Expressive spotlight cards (Otto in violet, Rose in pink, Klaw in blue), while the Call screen splits into an unmistakable upper dark-plum acoustic stage (Hermes speaking + Otto hand-off badge + equalizer bars) and a high-contrast lower transcript sheet with giant driving buttons. On the Feel page, the `"Felt good / Felt off"` scorecard lives right inside the hero header alongside live call timings so tuning feedback is immediate.

| Bot list | Conversation | Call screen | Feel page |
|---|---|---|---|
| ![Expressive Pulse Bot List](./02-expressive-pulse/01-bot-list.png) | ![Expressive Pulse Conversation](./02-expressive-pulse/02-conversation.png) | ![Expressive Pulse Call](./02-expressive-pulse/03-call.png) | ![Expressive Pulse Feel](./02-expressive-pulse/04-feel.png) |

- Sources: [01-bot-list.html](./02-expressive-pulse/01-bot-list.html) · [02-conversation.html](./02-expressive-pulse/02-conversation.html) · [03-call.html](./02-expressive-pulse/03-call.html) · [04-feel.html](./02-expressive-pulse/04-feel.html)

---

## Direction 3 — Night Cockpit (`03-night-cockpit/`)

**Rationale:** A dark AMOLED car-first direction (`#07070C` obsidian canvas, `#12111D` midnight cards, luminous `#A97EFE` Threebot purple, `#34D399` emerald gate/live status, `#FBBF24` amber direct/cues) engineered for zero-glare night delivery shifts on a dashboard mount. Everything prioritizes huge one-glance touch targets (`54dp`–`92dp` buttons on the Call screen, 2-up `"Call Otto"` / `"Call Hermes"` launch tiles on the Bot list, and a full-width bottom `"Start call · Hey Otto"` dock under the thumb). The Call screen shows `Direct mode` (`Otto` speaking with `Hermes` cues and `Supertonic 3`), paired with an unmistakable `"TAP TO MUTE · BARGE-IN ON"` pad and full-width `"END CALL"` bar.

| Bot list | Conversation | Call screen | Feel page |
|---|---|---|---|
| ![Night Cockpit Bot List](./03-night-cockpit/01-bot-list.png) | ![Night Cockpit Conversation](./03-night-cockpit/02-conversation.png) | ![Night Cockpit Call](./03-night-cockpit/03-call.png) | ![Night Cockpit Feel](./03-night-cockpit/04-feel.png) |

- Sources: [01-bot-list.html](./03-night-cockpit/01-bot-list.html) · [02-conversation.html](./03-night-cockpit/02-conversation.html) · [03-call.html](./03-night-cockpit/03-call.html) · [04-feel.html](./03-night-cockpit/04-feel.html)

---

## References, Licenses, and What Was Used

| Reference | License | How It Was Used |
|---|---|---|
| **Threebot** (`beejsbj/threebot`) | **MIT License** | Reused the mathematical bot-face silhouette & eye-pose aesthetic (`squircle`, `spark`, `flower`, `gem`, `cloud`, `ball`, `hex`, `dome`, `star` rendered fresh as inline SVGs), lavender light/dark surfaces, purple accent (`#4F46C8` / `#A97EFE`), and event-to-card structure (approval cards, question cards, quiet status rows). |
| **OpenBot Mobile** (`beejsbj/openbot`, `apps/mobile`) | **PolyForm Noncommercial 1.0.0** | **Look only — zero code, styles, markup, or assets copied (ADR 0003).** Borrowed plain-language UX patterns: bottom-reachable thumb-zone search/action controls, pinned top bot shelf with cutout unread/working badges, `"needs attention"` surface above the flat roster, crisp chat body readability, and reactive call stage with live transcript. |
| **Material 3 Expressive** (`m3.material.io`) | Official Design System | Extended corner radii (`20dp`–`48dp`, `full` pills), emphasized display/header weights, sentence-case labels, connected split/pill button groups, floating toolbars, and semantic tonal containers (`primaryContainer`, warning/approval contrast). |
| **OpenDots** (`CopilotKit/OpenDots`) | **MIT License** *(archived, merged into OpenBot skin)* | Conceptual reference for persistent bot identities that move fluidly between chat threads and voice calls. |
| **OpenDuet** (`CopilotKit/OpenDuet`) | **MIT License** | Conceptual reference for keeping the human in the loop with explicit approval cards and compact choice prompts. |
| **OpenFuse / "openmuse"** (`CopilotKit/openmuse` → `CopilotKit/openfuse`; also `diggerhq/openmuse` with no license file) | **MIT License** (`CopilotKit/openfuse`); **No license** (`diggerhq/openmuse`, look-only) | Conceptual reference for inline tool-output cards in chat and a composer action pill that morphs smoothly between voice/send/stop. |
| **Mobbin** (`mobbin-inspiration` skill) | Proprietary site | **Not consulted in this pass** — requires a signed-in browser session; no credentials were entered or bypassed. |

---

## Rendering Verification

All 12 HTML mockups are self-contained (inline CSS + inline SVG bot faces, using locally installed `Inter` and `JetBrains Mono` with `system-ui` fallback) and were rendered with headless Google Chrome at `412×915` CSS px and `2.625×` scale factor (`1082×2402` PNGs). Every PNG was visually inspected for contrast, alignment, and zero clipping/overflow.
