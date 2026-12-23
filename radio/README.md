# Radio's modules

- `contract`: the types engines, tools and voice share. Start with `Engine.kt`, `PhoneTools.kt`, `Voice.kt` and `Questions.kt`.
- `contract-fakes`: a fake for each, for your tests: `testImplementation(project(":radio:contract-fakes"))`. `ConversationTest` shows a whole conversation.
- `fake-text-engine`, `fake-live-engine`: two fake engines that register themselves. They are in the app only when you build with `-PradioFakes`.

To add an engine, worker or data collector, make a module that provides it `@IntoSet` (see `RadioParts.kt`), then list it in `settings.gradle.kts` and in the dependencies of `app/build.gradle.kts`.
