# The chat is ported from MIT sources; OpenBot stays behind the clean room

This amends ADR 0001, which said "the cost is that chat screens are written fresh." Burooj asked why Radio was reinventing chat when it could copy (T-269, 2026-12-14). Two of the references are MIT-licensed:

- **T3 Code** (`pingdotgg/t3code`), MIT, Copyright (c) 2026 T3 Tools Inc. Its mobile chat is what Burooj wants Radio's to look and feel like.
- **Threebot** (`beejsbj/threebot`), MIT, Burooj's own, built on T3 Code.

MIT allows translating their code into Kotlin and Compose directly, so Radio does. Where T-269 meets a design choice, it takes T3 Code's default.

Rules:

- **Credit every port.** A file that takes code from one of them starts with a header comment, `// Adapted from T3 Code (https://github.com/pingdotgg/t3code) at <commit>:`, naming each source path, the licence and "See THIRD_PARTY_NOTICES". A file that takes only numbers, such as sizes, timings or colours, says `// Values from …` in the same form. `THIRD_PARTY_NOTICES` at the repository root lists every such file and carries each project's full licence text with its copyright line. `NoticesTest` fails when the headers and the list disagree, or a licence text is missing.
- **Radio stays Radio.** It keeps its own name, icons and palette, and never shows "T3" in the app (`NoticesTest` checks the app's strings). The notices say plainly that Radio is unofficial and not affiliated with T3 Tools Inc.
- **OpenBot is unchanged.** It is PolyForm Noncommercial, so ADR 0003's clean room still applies: no agent working on Radio opens its code, and its ideas reach Radio only as a plain-language description written by a different agent.
- **Each slice's PR lists its source files,** and the reviewer checks that none is from OpenBot.

Fonts follow the same rule under their own licence: DM Sans, T3 Code's face, is bundled under the SIL Open Font License 1.1, and its text is in the notices.

To reverse: remove the ported files' code, rewrite the screens fresh as ADR 0001 first said, and drop their entries from `THIRD_PARTY_NOTICES`.
