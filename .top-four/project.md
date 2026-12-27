# Project: 8v8 fixed-team Unciv server (`mpserver/`)

**Users.** Players on phones holding one seat each (client not built yet), bots/LLM seats using the same HTTP API,
and Marc as host/admin.

**Journeys and code** (all under `mpserver/src/com/unciv/mpserver/`)
- Host creates a game and hands out seat tokens: `Main.kt` routes, `GameHost.create`, `TeamRules`.
- Player reads the view, plans, commits, sees what happened: `MaskedView`, `IntentValidator`, `GameHost`, `RoundEngine`.
- Player leaves or is late, AI covers: `GameHost.tick/leave/resolveRound`.
- Server restarts: `GameStore`, `GameHost.restore`.
- Bot or MCP seat: `agents/`. Replay: `viewer/`.

**Worst outcomes.** A player's acknowledged orders lost or done differently; enemy information leaked; a stuck round.

**Keep intact.** Upstream files (small diff budget), save format, one game per process, all engine work on
`gameThread`, every action through `IntentValidator`, old plan journals and clients still decode.

**Delivery.** Marc's standing instruction for Top Four in this repository includes commit, PR, adversarial review and merge.
For each verified batch, commit only the intended files on a branch, push to `Marcandy/Unciv-mp` and open a PR into
`master`. Review the actual PR diff, challenge failure cases and record the findings on the PR. Fix blockers, repeat
the checks and review any changes. Merge the reviewed commit once checks and branch requirements pass, then verify
the merge on `master`. Report any blocker without bypassing protections. Do not push to upstream or deploy.

**What the check misses.** HTTP routes (walk them with a live server on a spare port and a scratch `mp.data`),
Huge-map timings (`bench`), live agent integrations (the strategist has unit tests), Android/desktop builds, core tests in `tests/`.

**Speed.** The check builds in a fixed folder (`$TMPDIR/unciv-top-four`) because the build-cache key of `core` depends on the path.
