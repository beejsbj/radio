# Cockpit Radio

**CP Radio** is a native Android app for Burooj's S23+, and it is how Cockpit operates on the phone. You talk to your bots on Hermes Agent by voice, hands-free, and chat with them in an app that opens instantly. Later, the app becomes the phone's senses and hands for Cockpit.

The work is specified in tracker ticket **T-206** (`cockpit tracker show T-206`). The walking skeleton (T-207) is built: you can type to a bot and watch the reply stream in. Voice comes next.

- `plugin/`: the `cockpit` platform plugin, which serves Radio from inside Hermes Agent.
- `app/`: the Android app (Kotlin, Jetpack Compose, Material 3).
- `contract/fixtures/v0/`: recordings both sides test against.
- [docs/dev.md](docs/dev.md): how to build, test and install each part. Plugin tests: `plugin/test.sh`. App build and tests: `app/build.sh testDebugUnitTest assembleDebug`.
- [docs/contract/v0.md](docs/contract/v0.md): the contract between the app and its backend.
- [GLOSSARY.md](GLOSSARY.md): the vocabulary, such as call, gate, judge, live mode, direct mode, hand-off, cue and Hermes.
- [docs/adr/](docs/adr/): the decisions that would otherwise surprise a reader.
- [docs/research/](docs/research/): scout findings with sources, from the design session on 2026-12-13.
