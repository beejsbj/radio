# Tool parity: a bot over Radio has the tools it has on Telegram (T-236)

T-236 requires each bot to have the same tools in Radio that it has in Telegram, including terminal access when the profile grants it there.

## Why they differed

Hermes Agent grants tools per **platform**. For each turn the gateway asks
`tools.toolsets._get_platform_tools(config, platform)`, which reads the profile's
`platform_toolsets.<platform>` row and, when there is none, falls back to the platform's default
composite `hermes-<platform>`.

`cockpit` is a platform the plugin registers, and no profile has a `platform_toolsets.cockpit` row.
Its fallback composite, `hermes-cockpit`, is only visible from the scope that loaded the plugin (the
default profile). Hermes Agent registers a plugin platform in the loader's scope, and a turn for a
named bot resolves inside that bot's own scope, where `hermes-cockpit` is unknown and expands to
nothing. So the default profile (bot `hermes`) kept its core tools, and every named bot kept only its
MCP servers and the plugin tools it had registered (for Otto: tool search, chat-scrobbler, tududi,
`pulse`). No terminal, files, web, memory, skills or delegation.

Before the change, `plugin/proof/toolset-parity.py` reproduced exactly what Otto reported when asked
over Radio (`proof/T-236/otto-tools-before.txt`).

## What changed

`CockpitAdapter.toolsets_for_source` (`plugin/cockpit/adapter.py`). Hermes Agent asks every adapter,
each turn, for a toolset list that replaces `platform_toolsets.<platform>` for that source
(`gateway/run_turn.py::_resolve_enabled_toolsets_for_source`; the webhook adapter uses it for
per-route tools). Radio answers with what the bot's **Telegram** platform resolves to, read from the
bot's own config on every turn. So:

- every profile, including one created tomorrow, has parity with no config edit and no new row;
- a change to a bot's Telegram toolsets (`hermes tools`, `agent.disabled_toolsets`, a new MCP server)
  reaches Radio on the next turn, with no restart;
- `agent.disabled_toolsets` and MCP selections apply as on Telegram, because the same resolver runs.

No Hermes Agent file is edited and no profile config is touched.

**To make a bot differ on Radio on purpose**, give its profile a `platform_toolsets.cockpit` row. The
adapter steps aside for that profile and Hermes Agent uses the row. Only a value Hermes Agent reads as a
list counts: a list, or a string holding a list literal such as `'["web"]'`. Anything else (a `cockpit:` key
with no value, `{}`, a number, text like `'[terminal]'`) is "no row" to Hermes Agent, which would then give the
platform default (more tools than Telegram's row may have), so the adapter mirrors Telegram instead. The row is
checked before the Hermes-internal helpers the mirror needs are imported, so a Hermes Agent update that
renames one of them leaves a profile's own row standing.

**Edge cases (T-245).** Radio never gives a bot more tools than Telegram does:

- **MCP servers.** Hermes Agent lists the MCP servers a Telegram row selects by name, and drops the `no_mcp`
  sentinel. A list naming no server, used as Radio's row, means "every enabled server". So when Telegram
  gets no MCP server (the row has `no_mcp`, or names only switched-off servers), the adapter adds `no_mcp`
  to its answer. A row that names a server still gets just that server.
- **When the mirror fails** (the profile's config can't be read, say), the turn runs with **no tools at all**
  and `agent.log` says "could not mirror" at ERROR. The likeliest cause is a Hermes Agent update that renamed
  a private helper, which strips every bot on Radio at once, so `GET /cockpit/v0` also lists the affected bots
  in `tools_mirror_failing` (empty when all is well; it clears on the bot's next good turn). The platform default is not a safe fallback: on the default
  profile it adds the `kanban_*` tools, and it adds everything when Telegram's row is narrower than the
  default. This also applies to a profile with its own `platform_toolsets.cockpit` row, which the failed
  mirror cannot see. Fewer tools is the safe way to be wrong.
- Proof: `test_toolsets.py` (each case red first), and `plugin/proof/toolset-parity.py` over six made-up
  profiles (`docs/proof/T-245/`), never Burooj's own.

**New profile:** nothing to do. Give it its Telegram toolsets (or none: the default composite) and Radio
follows.

**Undo:** revert this change and deploy the plugin (`plugin/install.sh`, then
`plugin/restart-gateway.sh`). Bots go back to the old state: named bots have only their MCP tools.
There is no config change to roll back.

## Check it

On bjslab, with Hermes Agent's own Python (reads config only; changes nothing):

    ~/.hermes/hermes-agent/venv/bin/python plugin/proof/toolset-parity.py          # this checkout's plugin
    ~/.hermes/hermes-agent/venv/bin/python plugin/proof/toolset-parity.py --installed   # the installed plugin

It prints, for each profile, the toolsets and tools only on one side, and exits 1 on any difference.
On main it printed `0/9 profiles match`; on this change `9/9 profiles match`
(`docs/proof/T-236/`).

## Other per-platform differences

Looked at in every profile's config and in Hermes Agent's source. The ones that matter:

| Where | Telegram | Radio | Matters? |
| --- | --- | --- | --- |
| Tools (`platform_toolsets`) | per profile | now the same | fixed here |
| Approvals (`approvals.mode`, `deny` rules) | profile-wide | same | no difference. The bots run Hermes Agent's default `smart` mode, so a guardian model may approve a command it judges benign, on both platforms. Deny rules (`sudo*`, secret paths, `git push*`) apply on both. |
| Approval prompt | native buttons | plain text `/approve` or `/deny` in the chat; silence for `approvals.timeout` (300 s default) is a refusal | **yes, for the person**: until T-222 lands, a bot's approval request arrives as a chat message, and the turn waits for it |
| Skills (`skills.platform_disabled.<platform>`) | none set in any profile | same | no |
| Memory, `SOUL.md`, profile | per profile | same bot and memory | no. Radio is a separate **session** from Telegram (ADR 0004), so the running chat context differs, as intended |
| Platform hint | Telegram's | Radio's ("Markdown, from the Android app") | no |
| Display (`display.platforms.telegram`: streaming, cleanup) | set | Radio uses tier `high`; streaming follows global settings | cosmetic |
| Slash-command menu and permissions (`platforms.telegram.extra`: Rose's `command_menu`, `user_allowed_commands`, `allow_admin_from`) | Rose only | not mirrored | **possibly**: Rose's Telegram command allowlist does not apply on Radio; check `/approve` works there (see approval proof) |
| Discord-only toolsets (`discord`, `discord_admin`) | n/a | not granted | intended |

## Approvals over Radio: the finding that decides whether this ships

Giving a bot a terminal over Radio is the point of parity, so what Hermes Agent does with a command
that needs approval was checked first, then tried live.

**The gate (`approval/gate.py`), proven in `docs/proof/T-236/approval-probe-gate.txt` (7/7).** Radio is a
gateway session (`HERMES_SESSION_PLATFORM` is `cockpit`). In `manual` mode a flagged command is
never run without a human: with no notifier registered the call returns `pending_approval`; with one,
the request goes out through the adapter as a plain-text prompt and the turn waits for `/approve` or
`/deny`; silence for `approvals.timeout` (300 s) is a refusal; `/deny` refuses; `/approve` allows.

**But the bots do not run `manual`.** Every profile runs Hermes Agent's default `approvals.mode: smart`
(`approval-mode-check-otto.txt`): a guardian model judges the command first, and only an `escalate` or
`deny` reaches a human. An `approve` runs the command with no one asked.

**Live probe over Radio, with the branch plugin installed (`approval-probe-live-otto.txt`).** The probe
makes a temporary directory and asks Otto to `rm -rf` it. The directory was gone about ten seconds
later; no approval request appeared on the stream; `/deny` and `/approve` then answered "No pending
command". So the flagged command **ran without a human answer**.

What is established: the command ran without a person approving it, within seconds, and **the guardian
ran**. Otto's own `agent.log` (`docs/proof/T-245/agent-log-guardian-lines.txt`) has, for each of the two
probe turns, one line `agent.auxiliary_client: Auxiliary approval: using anthropic (claude-opus-5-5)`: at
11:51:53 and 11:52:38 local time (16:51:53Z and 16:52:38Z), each after the turn started and before
`tool terminal completed`, and the only lines naming the guardian in that window. (The gateway's own
`gateway.log` has no approval line for it; the guardian's line is in the bot's profile log.)

What is not established: its verdict. The log has no verdict line. That it said `approve` is inferred, from
the command running with nobody asked, which is what `smart` mode does for an `approve` and not for an
`escalate` or `deny`.

**What was done about it.** The brief for T-236 says to stop and report if a flagged command could run
without approval. The branch plugin was therefore taken off the live gateway again (main's plugin
`4ea73ca` restored, both restarts in `gateway-restarts.log`) and Otto over Radio was checked to have no
terminal again (`otto-tools-live.txt`). **Nothing is left live: bots over Radio still have the old, thin
toolset until this change is merged and deployed.**

**The decision this needs from Burooj** (it is a policy choice, not a code one):

1. Accept `smart` as the approval on Radio, as on Telegram (a guardian model may approve a benign
   flagged command). Merge as is.
2. Hold the terminal on Radio to a human: set `approvals.mode: manual` for the bots. That is
   profile-wide, so Telegram changes too, and every flagged command then asks a person. Hermes Agent has
   no per-platform approval mode.
3. Give Radio parity except the terminal (a `platform_toolsets.cockpit` row per profile that omits
   `terminal`, which the adapter respects). Parity is then incomplete by design.

Until T-222 lands, any approval request on Radio is a plain text message in the chat and `/approve` /
`/deny` are typed (the live probe could not show this working, because nothing was asked).
