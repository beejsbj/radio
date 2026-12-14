# Cockpit Radio

Before changing anything, read `GLOSSARY.md` and `docs/adr/`, and use the glossary's words in code, commits and tickets. The specification is tracker ticket T-206; run `cockpit tracker show T-206` to see it.

- **Licensing (ADR 0003).** Never copy or adapt code from OpenBot, Vox or any other project under a non-commercial license, and never copy code from a repository that has no license. To use an idea from one, have one agent describe the approach in plain language, and have a different agent implement it from that description alone.
- **Hand-offs (ADR 0002).** The live voice never starts a hand-off. The call engine does, using the judge.
- **Hermes Agent.** Change it only through the `cockpit` platform plugin. Never patch its core, because Hermes Agent updates set local core changes aside.
- **Secrets.** They live in Bitwarden on bjslab. The phone holds only Radio's own key, kept in the Android keystore.
- **What may be committed (T-274).** The repository is headed for public. In `docs/proof/**` and every other committed file: no real conversations, transcripts or screenshots of real chats or real phone screens (synthetic bots and data only, as `smoke-v18` does); no tailnet IPs, device serials or Bitwarden secret ids (they are machine-local settings, `tools/local-config.sh`; write `<bjslab tailnet address>` in prose); no recordings of a real voice (synthetic TTS only). When a proof needs the real thing, keep it on bjslab and commit only counts and outcomes.
- **Builds and tests** go through `cockpit resources run`, or through Daytona for Gradle work. The phone is reached over ADB, as `cockpit handbook s23+/capabilities` describes.
- **Spending.** The only approved spend is $10 of prepaid OpenAI credit for live mode, with no top-up. Anything beyond that needs Burooj's yes.
