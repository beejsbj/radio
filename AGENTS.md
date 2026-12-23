# Radio

Radio is Burooj talking to his phone. The plan is in the [issues](https://github.com/beejsbj/radio/issues); start with the pinned one. This file overrides any agent rules that come in with upstream code.

- **Don't stop to ask.** Make the choice, note it on the issue and continue. If something needs money, a sign-in or a tap from Burooj, use the fallback and list it in the final report. Ask first only before deleting someone's data or spending.
- **Pass `-R beejsbj/radio` to every `gh` command.** Without it, `gh` can pick the upstream project, and your comment or PR lands on a stranger's repo.
- **Finish on the phone.** An issue is done when it works on the S10, spoken where it's a voice feature. Passing tests isn't enough. Say first what was cut, reduced or left off by default.
- **Copy freely** from the projects named in the issues. Licences don't limit this personal app. For OpenBot and Vox, learn from the code and write our own.
- **Old Radio** is the `radio-v1` branch. Read it with `git show origin/radio-v1:<path>`. Its docs describe the old app. Its phone, key and speech notes in `docs/dev.md` are still useful.
- **Code layout.** Radio's code goes in new modules. Keep edits to upstream files small, so upstream merges stay easy.

## Test phone

- Test on the Galaxy S10. Only the issues for the first S23+ build, the final check and removing old Radio may touch the S23+, and only for what they say. `cat "$(cockpit handbook s10)"` says how to reach it. Check it's the S10 and set `ANDROID_SERIAL` for each run. Never change the shared default or fall back to another phone.
- Hold the phone lock for every phone step. On bjslab: `flock -o -w 1800 /home/admin/.cache/cockpit-radio/phone.lock <command>`. From the Mac: `tools/with-phone.sh <command>`, which takes the same lock. Install, test and tidy up inside one lock. Do long thinking outside it.
- Another branch's build may be on the phone. Install yours with `adb install -r -d`. Never uninstall Radio. For a fresh install, use an emulator, or run `adb shell pm clear dev.burooj.cockpitradio` on the S10 inside the lock. Never do that on the S23+.
- The S10 has no Tailscale. It reaches test services on bjslab through `adb reverse` or the home network.
- Use invented data and test credentials. Never copy a personal device key. Exceptions: the one question to a real bot in the Direct mode issue, and the final check and removal issues, which connect to the real Hermes, T3 Code and archive with a key issued for that phone.
- Speak to it in whatever the room sounds like, at any hour. Report results, not questions.

## Builds

- JDK 17. Heavy builds and tests go through `cockpit resources run` on bjslab, GitHub Actions or the Mac. Pass `-PVERSION_CODE` where there is no `.git`. Daytona can't build Radio.
- All builds for phones are signed with one shared debug key, kept outside the repo. `radio-v1:docs/dev.md` says where it is and how to check it.

## Limits

- **This repo is public.** In commits, issues and PRs: no real messages, names, screens or voices, no network addresses, no device serials, no secret ids. Keep real proof on bjslab and post counts and outcomes.
- **Keys** stay in Bitwarden on bjslab. Provider keys never go on the phone. It may hold its own Radio key, sign-in tokens and Termux key in secure storage.
- **Hermes and T3 Code** are never patched. Test against separate test copies, with the exceptions above.
- **Money.** Spend nothing beyond the prepaid credit already approved for Live mode.

## Pull requests

- One issue per PR, with `Closes #n`, what was tried on the phone and what happened. CodeRabbit reviews it, plus one agent that didn't write it. Fix real problems; don't chase style. When CI passes and no real problem is open, merge it yourself.
- If two rounds of fixes don't settle it, hand it to a fresh agent.

Private notes with the reasons behind the plan are on the Mac: `~/BJsWorkspace/Chats/2026-12-22-radio-restart/KEEP.md`. They stay out of this repo.
