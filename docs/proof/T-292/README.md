# T-292: the Feel page as PICK.md drew it, and screenshot coverage

Synthetic bots and data only (T-274). Images are Robolectric's drawing, not the phone's.

| # | Criterion | Proof | Red at main |
|---|---|---|---|
| 1 | Screenshots of Feel, setup, the update banner and the share picker at 1× and 1.3× font, light and dark | `FeelSurfacesScreenshotTest`: `before/` (main's UI) and `after/` (this PR), 16 images each | n/a: the images are the proof |
| 2 | Feel's choices are connected button groups; its sections are `surfaceContainer` cards; every row at least 48 dp | `FeelLayoutTest` (semantics touch bounds at 1× and 1.3×, group neighbours at most 4 dp apart, card pixels equal `surfaceContainer` in both palettes), plus `after/feel-*.png` | `red-layout.txt`: slider 44 dp tall; 0 buttons in the Talking group; 0 cards |
| 3 | The work-log shimmer, the activity row and the voice halo stop with animations removed | `ReducedMotionTest` (distinct pictures over 3.2 s: 1 with animations removed; more than 1 in the controls with animations on) | `red-reduced-motion.txt`: the work log kept moving (6 pictures); its running mark was an expressive `LoadingIndicator` |

Setup, the update banner and the share picker are unchanged by this PR (only the shell's loading mark changes, which the share picker shows while bots load), so their `before/` and `after/` images match; they are the baseline coverage the review asked for (item F).
