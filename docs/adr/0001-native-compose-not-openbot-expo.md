# Native Kotlin and Compose, not a copy of OpenBot's Expo app

Burooj wanted to copy as much code as possible from the reference projects, and OpenBot's phone app, the one he liked, is Expo/React Native. We chose native Kotlin with Jetpack Compose anyway, for four reasons:

- Every piece of the voice layer worth copying is already Kotlin: soniqo's speech SDK, hermes-relay's barge-in, and OpenBot's own speech module.
- The look he asked for is Material 3 Expressive, and Expo only offers part of it.
- The later phone-bridge phase needs accessibility, location, usage access and background services, which are native Android work.
- OpenBot's message list and cards are tied to its own data model, so they would not have copied cleanly anyway.

The cost is that chat screens are written fresh. OpenBot and Threebot serve as the visual reference and as the specification for turning backend events into cards.
