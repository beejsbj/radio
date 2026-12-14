# T-271 proof: "Open Never sleeping apps" falls through when Android refuses a screen

Mac lane, one build at a time. `summary.txt` has the red and green results (raw logs trimmed).

| Criterion | Proof | Result |
|---|---|---|
| A refused or missing screen falls through to the next candidate | `SettingsLinksTest` "a screen Android refuses to start falls through to the next one" (first candidate throws `SecurityException`, second opens) and "a screen that is missing falls through…" (`ActivityNotFoundException`, then `SecurityException`) | red on main (it tried only the first screen), green now |
| When every candidate fails, Radio opens its own app-settings page and shows the hint | `SettingsLinksTest` "when every screen fails Radio's own settings page opens, with a hint on where to look" (the hint is one line and names "Never auto sleeping apps"); two guards: a screen that opened has no hint, and if Radio's own page fails too nothing is claimed | red on main, green now |
| On the S23+ the button opens a settings screen | not run: the device runner's, after 2 am (Burooj is using the phone until then) | recipe: Setup → "Open Never sleeping apps" should open a Settings screen: Samsung's list if Android allows it, else Android's battery list, else Radio's own App info with a toast "Opened Radio's settings instead. Look for: Settings > Battery > Background usage limits > Never auto sleeping apps" |
