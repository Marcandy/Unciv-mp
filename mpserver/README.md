# mpserver: authoritative team multiplayer for Unciv

Server for fixed-team games (default 8v8, Allies vs Axis) where no player waits long: everyone plans
the same turn at once, a turn timer bounds every round, and the AI covers absent or late players.
New module only: outside `mpserver/` the fork changes `settings.gradle.kts` and `build.gradle.kts`, a few lines each.

## Run

```bash
./gradlew :mpserver:run                                   # server on 127.0.0.1:8090, prints the admin token
./gradlew :mpserver:run -PserverArgs="bench Large 100"    # 8v8 timing benchmark, all 16 civs AI
./gradlew :mpserver:test                                  # round rules: teams, sealing, offline, timeout, restart
```

Set `MP_ADMIN_TOKEN` to fix the admin token. One process hosts one game at a time: when it is won, or closed by
the host, the next can be created. On boot it restores the latest game that was not closed from `mpserver/data/games/`.

## Round model: Plan & Commit with a turn timer

1. **Plan.** Every seat sees the state at the start of the round and submits intents. They are checked
   right away against that seat's knowledge, buffered, and fsynced to `plans.jsonl` before the reply.
2. **Seal.** The round closes when every PRESENT seat has committed, or when the timer runs out
   (`TurnTimer`: 12 s per turn up to turn 50, ramping to 36 s at turn 100; ~350 ms of server time per round on Huge at turn 150). If nobody is present the game
   pauses instead of running unattended.
3. **Resolve** (`RoundEngine`). Civs act one at a time in a seeded order that alternates teams
   (Allies, Axis, Allies, ...), then city-states and barbarians, each followed by its `endTurn()`; then
   every civ gets `startTurn()`. Per seat:
   - committed: its plan; with `delegateRest` (default) the AI also handles units and empty queues, without diplomacy or spending (`PLAN+AI`), otherwise nothing else moves (`PLAN`)
   - present but late: whatever it planned, then the same AI stewardship (`PLAN+AI`)
   - OFFLINE (no authenticated request for 120 s, or it left): full AI if uncommitted (`AI`). A commit still
     controls that round after disconnect or restart, even if another player returns first.
4. **Persist.** The new save replaces `save.txt` atomically, then `plans.jsonl` is cleared. A crash at any
   point restarts from the last round boundary with every acknowledged plan re-applied.
   If the separate replay file cannot be written, the server logs the error and continues play.
   The frame remains available in memory until restart, after which the replay may have a gap.
   If writing the result or game save fails, the server retries the same resolved round every second.
   The summary stays on the last saved turn without a deadline. Views and new orders return HTTP 503
   until the save succeeds. Refresh before retrying a commit because it may already have been recorded.

### Intents

| Type | Fields | |
|---|---|---|
| `research` | `tech` | Several in one batch are researched in the order listed |
| `build` | `city`, `item` | Several in one batch are built in the order listed, ahead of the old queue |
| `buy` | `city`, `item` | Pays gold; prices are in the view's `buyOptions` |
| `policy` | `policy` | Pays culture; see `me.adoptablePolicies` |
| `move` | `unit`, `x`, `y` | A longer move continues in later rounds until it arrives, gets a new order or meets an enemy |
| `attack` | `unit`, `x`, `y` | Moves into range first if needed; see `units[].attackTargets` |
| `foundCity` | `unit` | Where the settler stands |
| `upgrade` | `unit` | Pays gold, in own territory; see `units[].upgradeTo` and `upgradeCost` |
| `hold` | `unit` | Stay put this round (military units fortify) |
| `note` | `text` | Private to the seat. Does not issue a unit order. |

Only the fields listed for each supported action enter the plan. For example, a
`unit` left on a note cannot stop a settler, and `text` left on a research order
does not appear in teammate views or new replay frames.

A later batch in the same round is a newer decision: its builds go in front and its research replaces the rest.
Buying a queued item removes its first entry. The remaining builds in that batch still go ahead of older orders.
Until it commits, a seat can start over with `"replace": true` in the batch (no intents = empty plan). The view shows the
open round's `plan` and `committed`, so a reopened client can pick up where it was.
The view includes the same `roundDeadline` as the summary in Unix milliseconds.
The brief shows it in UTC. Paused and finished games have no deadline.
The commit response lists pending seats in `waitingFor` for its returned turn.
Once `sealed` is true that list is empty.
Use `planBatches` to see the accepted orders grouped by submission, oldest first.
Empty and rejected groups are omitted. The flat `plan` alone loses priority information.
For example, separate Worker then Scout submissions put Scout first. Resending the
same orders in one batch would put Worker first. Leave an unchanged plan in place.
The seat's `me.researchQueue` and `cities[].buildQueue` list the current item first, followed by
the rest in order. These queues reflect resolved rounds. Pending orders stay in `plan` until resolution.
Teammates see each other's open orders in `teamPlans`, except notes.
Each explored tile lists the name and owner of every unit in sight in `visibleUnits`.
This includes escorted civilians. Tiles under fog have an empty list. The original
`unit` and `unitOwner` fields still describe the first visible unit.
With `delegateRest`, the AI leaves units alone that had an order this round, keeps builds the player set, and spends
no gold (it picks builds only in cities the player left to it). Results are private: each seat reads
its own in the view's `lastOrders` (also in the brief).

## Teams

`TeamRules` builds fixed teams from what Unciv already has, without touching core:
- an in-memory extension mod `MP Fixed Teams` carrying the `Diplomatic relationships cannot change`
  mod option, listed in `GameParameters.mods` so every reload rebuilds it. Unciv's AI then never declares
  war or offers peace, and trade logic drops war/peace offers;
- at game start all majors meet; teammates are at peace; the teams go to war at `warFromTurn` (default 20; the default map has 4 city-states to leave room for 16 majors);
- a team wins when every enemy major is gone or it holds every enemy original capital; Unciv's own
  victories (science, culture, diplomacy, time) count for the winner's team.

Teammates also get a permanent defensive pact (no expiry flag) and open borders. The AI reads defensive
pact partners as allies (`core/.../AlliedMilitaryAutomation.kt`): it judges threats per city from nearby
units, besieges together with allies, and defends allied cities under attack; Aggressive and Loyal
personality values scale siege commitment and help radius.

Clients need the same one-line mod so their diplomacy screen hides war/peace buttons. Not done yet:
shared vision, starting positions grouped by team, open borders between teammates.

## Architecture decisions

| Decision | Why |
|---|---|
| **Server runs the real `core` module headless** | One rules engine and one AI for server, Android and iOS. |
| **Plan & Commit, not live simultaneous or sequential** | Round time is the slowest *present* player capped by the timer, never the sum of 16 players. No first-mover race against enemies, and the engine still sees one civ acting at a time. |
| **Round loop in `RoundEngine`, built on public `TurnManager` calls** | Replaces `GameInfo.nextTurn()` without editing it. |
| **One game per process** | `UncivGame.Current.gameInfo` is read by engine logic (trade offer text, era filters), so two games in one JVM would read each other's state. A second `POST /games` is refused while a game is running. |
| **Masked view model** (`MaskedView` on upstream `GameView`/`TileView`) | Used by bots and tests now. The Android/iOS client (Unciv UI) needs a masked `GameInfo` instead: see Next. |
| **One intent gate** (`IntentValidator`): `check` on submit, re-checked by `apply` at resolution | Earlier civs in the order may have changed the world. Everyone's input is untrusted. |
| **Canonical settings profile** (`canonicalSettings()`) | Settings that change game logic are game rules on the server, not preferences. |
| **Admin token** for create, autoplay and replay; seat tokens for everything per seat | The replay shows the whole map; autoplay moves the game for everyone. |

## API

| Method | Path | Auth | |
|---|---|---|---|
| POST | `/games` | admin | Create. Body `CreateGameRequest` (teams, externalSeats, mapSize, turnTimer). Returns `gameId` and a token per seat. |
| GET | `/games/{id}` | none | Turn, seats with team/presence/committed, round deadline, winning team |
| GET | `/games/{id}/wait?after=N&civ=X` | seat (optional) | Wait until turn > N, victory or closure (25 s max). With a token it is the seat's heartbeat. |
| GET | `/games/{id}/view/{civ}` | seat | Masked view model |
| GET | `/games/{id}/brief/{civ}` | seat | Same view as text |
| POST | `/games/{id}/intents` | seat | `IntentBatch` → planned / rejected with reasons |
| POST | `/games/{id}/commit` (alias `/end-turn`) | seat | `CommitRequest{civ, delegateRest}` → `CommitResult`, with the `RoundResult` (own orders only) if this commit sealed the round |
| POST | `/games/{id}/presence/{civ}?present=false` | seat | Leave: the AI plays the seat from now on |
| POST | `/games/{id}/seats/{civ}` | admin | New token for a seat (the old one stops working), or hand an AI civ to a late joiner |
| POST | `/games/{id}/close` | admin | Give up the running game; its files stay, but it is not restored |
| POST | `/games/{id}/autoplay?turns=N` | admin | Every seat leaves. Play up to N rounds, stopping at victory, then pause. Supply one integer from 1 to 1000. Invalid or missing counts return 400 without affecting players. |
| GET | `/games/{id}/replay` | admin | Full-map replay frames for `viewer/` |

## Replay viewer

Save the admin replay response as `replay.json`, then run `python3 mpserver/viewer/build_viewer.py replay.json game.html`
from the repository root. Open `game.html` locally. The file includes the full map, orders and strategist reasoning.
Share it only with people allowed to see the whole game.

The map shows the start of the selected turn. Seat labels show who handled the preceding round.
New frames include resolved orders even without a written explanation and omit private note orders.
Older recordings may only say that a seat went offline. New exports include the last saved turn so
the viewer can flag gaps even at the end of the recording. It shows
only the timing categories measured by that version of the server.

Run `node --test mpserver/viewer/viewer.test.js` to check playback and timing calculations against
both the current format and the original recording in `mpserver/viewer/replay.html`.

## Agents (not part of the MVP)

For a repeatable local demo, start the server and set the same `MP_ADMIN_TOKEN` in
the client shell. From the repository root, run

```bash
python3 mpserver/agents/strategist.py --policy persona --turns 80 --offline-at 40 --offline-turns 15 --out mpserver/replay.json --close-on-success
```

The strategist leaves Rome when it finishes or is interrupted. With no other players
present, the game pauses. By default it stays on the server. Use `--close-on-success`
only for a disposable demo. It closes the whole game after the replay is written,
freeing the server for another run. Failed exports leave the game available for recovery.
The client creates missing output folders and replaces an existing replay only after
writing a complete file.

Use `--every` with a positive decision interval. A zero `--offline-at` disables
the absence. Otherwise the AI plays up to `--offline-turns` rounds (1–1000),
stopping at the requested final turn or victory. Use full option names.
`--policy claude` requires `ANTHROPIC_API_KEY`. The persona demo makes no model calls.

The strategist sends the viewed turn with orders and commits. If the timer beats it,
it drops the stale request and resumes on the current turn. If Rome is eliminated
while other teams are still playing, the demo stops and exports the replay so far.

### Play one existing seat through MCP

Configure your MCP client to launch `mpserver/agents/mcp_server.py` over stdio with
Python and the [MCP SDK](https://pypi.org/project/mcp/) installed. For example, use
`uv run --no-project --with mcp==2.4.1 python /absolute/path/to/mpserver/agents/mcp_server.py`.
Set `GAME_ID`, `SEAT` (the exact civilization name) and `SEAT_TOKEN` in its environment.
Set `GAME_URL` if the server is elsewhere. Keep the admin token out of the seat client.
Use the MCP argument names below. Unknown top-level arguments, including HTTP
spellings such as `expectedTurn`, are rejected before sending a request.

1. Call `get_brief` or `get_view`. Stop sending orders on `winningTeam` or `eliminated`.
   Pass the turn and plan revision as `expected_turn`
   and `expected_revision` to each edit and commit. Use the latest returned `planRevision`.
2. `submit_intents` appends by default. Before committing, `replace=true` discards the
   earlier plan even if all new orders are rejected. Use an empty list to clear it.
3. `end_turn` delegates remaining work to the AI by default. Use `delegate_rest=false`
   for a manual turn. On 409 refresh the view before deciding whether to submit again.
4. If the round is still open, call `wait_for_turn` with `after` set to the committed
   turn. Stop on `winningTeam` or `closed`. A pending wait can report closure, then new requests
   for that game return 404. Check `turn` before planning again. Use `after=-1` for immediate status.
5. When stepping away, call `leave_seat` to release other players immediately. This
   keeps existing commitments. Another seat request marks you present again.

Run `python3 -m unittest discover -s mpserver/agents` with the SDK installed to include
the MCP tests. The strategist and HTTP client can still run without the SDK.

Note that agents running on the server host can read `data/games/*/save.txt`.

## Next

1. **Client path for Android and iOS** (Unciv app + Unciv4iOS): masked `GameInfo` (v3 Stage-1 masker) with
   `MaskRoundTripTest` and `MaskLeakTest` written first; the client plays the round locally on it and
   sends its actions as intents.
2. More unit intents: promotions, worker improvements, pillage, air units.
3. WebSocket push of round results; push notifications (APNs/FCM).
4. Team features: shared vision in the masker, team-grouped starts, teammate open borders.
5. Measure a 16-civ map on a mid-range Android phone (client apply time per round).

## Round reliability and client retries

Hosts can guard autoplay with `/autoplay?turns=2&expectedTurn=12` (Python
`autoplay(game_id, 2, expected_turn=12)`). Reuse the starting turn if the reply is lost.
If any rounds have advanced, the server returns 409 before disconnecting anyone. Read
the current turn before deciding how many rounds remain, especially after a save error.
Without this optional guard, each successful request advances the game again.

Send `expectedTurn` (the turn from the planning view) with `IntentBatch` and
`CommitRequest`. A mismatched turn returns HTTP 409 before persisting the request;
refresh the view and re-plan. The field is optional for legacy clients. Python callers
can pass `expected_turn=turn` to `Seat.submit` and `Seat.end_turn`.

To guard against a lost reply or edits from a second device, also send `expectedRevision`
(Python `expected_revision`) with both calls. Start with `planRevision` from your view.
Use the new revision from each submission for the next edit or commit. It starts at zero
per seat each turn and advances once per recorded batch, even a clear or an all-rejected
batch. After a timeout, retry with the **same** turn and revision. On 409, read the view
and reconcile before sending more orders. Omitting the revision allows repeated orders as before.

The first commit locks in `delegateRest`. While waiting for other players, check
`committedDelegateRest` in your view (null before commitment). Retrying with the same
choice is safe for that turn. A conflicting choice returns HTTP 409 and leaves the first
commit intact.

A living seat's first authenticated request starts a paused round's timer. Further
heartbeats do not extend it. Eliminated seats can read their views but cannot submit
plans or commits, block living players, or keep unattended rounds running.

Creation validates map size, difficulty, teams, seats, and timer settings before creating
files. Recovery repairs an unfinished journal tail; corruption in a complete journal
record stops startup for investigation instead of silently discarding actions.
See [the architecture, five-fix plan, and adversarial review](docs/reliability-review.md).
