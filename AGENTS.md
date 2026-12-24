# Radio

Radio is one Android app that lets an agent use the phone. It is a fork of [Android Remote Control MCP](https://github.com/danielealbano/android-remote-control-mcp), with shell and ADB as part of the same MCP server. This file overrides any agent rules that come in with upstream code.

- **One thing.** Shell, ADB and turning them on are ordinary Radio tools beside the screen and app tools. They share one layer: the same names, settings and way of reporting errors. Someone calling Radio shouldn't have to know what is underneath. Radio does this itself, with nothing else to install: its own ADB client (`radio/adb`) in place of Shizuku, and its own SSH server in place of Termux.
- **Small.** No voice, engines, bots or model services. Those are shelved on `radio-v2`. Don't bring them back unless Burooj asks.
- **Pass `-R beejsbj/radio` to every `gh` command.** Without it, `gh` can pick the upstream project, and your comment or PR lands on a stranger's repo.
- **Keep edits to upstream files small**, so upstream merges stay easy. `git fetch upstream && git merge upstream/main` brings in updates.
- **Say first** what was cut, reduced or left off by default.

## Earlier versions

- `radio-v2`: the voice app, shelved 2026-12-24. Its Termux client (`radio/termux`) works and is there to reuse. Its ADB client is already in `main`. Read files with `git show origin/radio-v2:<path>`.
- Tags `radio-v2-wake-phrases` and `radio-v2-his-voice`: unfinished voice work that never reached `radio-v2`.
- `radio-v1`: the first app. Its phone, key and speech notes in `docs/dev.md` are still useful.

## Test phone

- Test on the Galaxy S10. Touch the S23+ only when Burooj asks for it. `cat "$(cockpit handbook s10)"` says how to reach the S10. Check it's the S10 and set `ANDROID_SERIAL` for each run. Never change the shared default or fall back to another phone.
- Hold the phone lock for every phone step. On bjslab: `flock -o -w 1800 /home/admin/.cache/cockpit-radio/phone.lock <command>`. From the Mac: `tools/with-phone.sh <command>`, which takes the same lock.
- Install with `adb install -r -d`. Never uninstall Radio. For a fresh install, use an emulator, or run `adb shell pm clear dev.burooj.cockpitradio` on the S10 inside the lock. Never do that on the S23+.
- Use invented data and test credentials.

## Builds

- JDK 17. Heavy builds and tests go through `cockpit resources run` on bjslab, GitHub Actions or the Mac. Pass `-PVERSION_CODE` where there is no `.git`. Daytona can't build Radio.
- All builds for phones are signed with one shared debug key, kept outside the repo. `radio-v1:docs/dev.md` says where it is and how to check it.

## Limits

- **This repo is public.** In commits, issues and PRs: no real messages, names or screens, no network addresses, no device serials, no secret ids.
- **Keys** stay in Bitwarden on bjslab. The phone may hold only its own keys, in secure storage.
- Spend no money without asking.
