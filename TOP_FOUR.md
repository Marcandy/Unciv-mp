# Top Four run log

## Current checkpoint

Cycle 12 verified on `top-four/round-status` from clean `master` at `7cf564cea`.
39 outcomes across twelve cycles. Check the [cycle PR](https://github.com/Marcandy/Unciv-mp/pulls?q=is%3Apr+head%3Atop-four%2Fround-status) before resuming.
[PR #9](https://github.com/Marcandy/Unciv-mp/pull/9) merged. HB-1 and HB-2 still await the owner.
Local delivery evidence is in mpserver/DEV-DIARY.md.

Deferred C items include vague queue-full and malformed-body errors.
`strategist.py` still offers war declarations and does not use the new orders.

## History

### Cycle 12, 2026-12-30

Ranked after a two-seat HTTP walk and a Tiny game that ended on turn 204. HB-1 (team communication)
and HB-2 (replay or orders) still depend on owner choices. No overlap with these fixes.

1. A. The sealing commit listed both seats as pending for turn 0. Scope the roster to its returned turn.
   Keep Germany pending on the first commit. Check a solo seal too.
2. A. A poll across host closure returned a live deadline after 25 seconds even with a replacement game.
   A poll at the winning turn also waited 25 seconds. Wake on durable closure or victory and mark closure
   in the old summary. Check normal waits, failed writes and restored winners.
3. A. Both seats were told to submit orders after victory and got 409. Show the winner and own elimination
   in the view and stop prompting ineligible seats in the brief. Check a living player can still plan.
4. B. A timed seat must pair two requests to know its planning window. Include the summary deadline with
   the same turn's view and brief. Check that reading it never extends the clock or starts a paused game.

The prior scan treated a missing winner as polish. Playing to victory showed the brief actively invited
invalid orders. The demo also lost its replay export after Rome's elimination between decisions.
The demo now stops and exports. Existing order checks still reject late writes.

Review caught a mixed-version failure. Older servers report victory only in the summary, so the
demo still checks it on conflict when the view lacks that field. Other same-turn conflicts propagate.

All four regression checks failed on their old snapshots. Passed 77 Kotlin, 25 Python and 6 viewer tests.
In a live MCP and HTTP game the first commit waited for Germany, the second waited for nobody and
the deadline matched across the view, brief and summary. A pending wait ended on closure with the old
ID and no clock. A replacement game restarted paused. Both players saw the winner in another game
and a final-turn wait took 0.01 seconds. Failed closure and restored victory also passed locally.
Revert this batch to roll back. No journal or save changes.

### Cycle 11, 2026-12-30

Baseline green. Ranked from MCP stdio sessions with a scratch two-seat server.

| Snapshot | Tier | Observed gap and decision |
| --- | --- | --- |
| c11-1 | A | A manual commitment became PLAN+AI and founded Washington. Pass delegate_rest through and preserve the default AI choice. |
| c11-2 | A | Clearing a plan acknowledged revision 2 but Mining executed. Forward replace with the existing guards and retain append by default. |
| c11-3 | B | The SDK hid a 409 behind a generic execution error. Return specific refresh instructions for expected conflicts. Keep unexpected failures private. |
| c11-4 | B | Germany waited for America after its MCP client exited. Support waiting with a heartbeat or explicitly leaving the seat. Keep disconnect alone reversible. |

HB-2 and HB-1 remain owner decisions. Use the existing Python seat client and SDK.
Each operation must still use seat credentials and the existing HTTP API. Roll back the MCP
adapter, tests and documentation together.

Each snapshot failed its new test. Direct HTTP testing in earlier cycles missed the
SDK silently dropping arguments outside the advertised schema. Tested via MCP stdio
with a real server and no admin token in the adapter. After clearing Mining and choosing
Archery, both stale edits and stale commits returned 409 guidance. A restart kept the
manual commitment. Waiting returned on Germany's commit and only Archery resolved.
Leaving released Germany immediately. Rejoining restored normal default AI help.

Review of [PR #9](https://github.com/Marcandy/Unciv-mp/pull/9) reproduced the same SDK
behavior with the HTTP spellings of the guards. On the first PR commit, three calls
with unknown arguments reached the server. The adapter now checks top-level names
against the published tool schema before dispatch.

Passed 22 Python tests with MCP 2.4.1, 6 viewer tests and 76 multiplayer tests with a
forced test rerun. Without the optional SDK the seven MCP tests skip. No external model,
full core suite, desktop or mobile run. Abrupt disconnects still rely on presence expiry.

### Cycle 10, 2026-12-27

Baseline green. Ranked from scratch games using the strategist CLI. Only the demo client changes.

| Snapshot | Tier | Evidence, boundary and control |
| --- | --- | --- |
| c10-1 | A | Interrupting JSON output truncated a previous replay. Write beside the destination and replace only on success. Check nested paths, failed writes and a normal replacement. |
| c10-2 | A | Rome stayed present after exit. Turn 6 became 7 and the next demo got 409. Leave on exit, including errors. Keep the game by default and offer explicit closure only after export. Never close an unrelated game. |
| c10-3 | A | A four-turn absence at turn 2 took a three-turn game to 6. Bound autoplay by remaining turns and verify a normal return to play. |
| c10-4 | B | Zero decision interval and missing model key left a new game occupying the only slot. A misspelled policy silently ran persona. Validate before creating a game and keep offline persona usable without a key. |

HB-2 and HB-1 await owner choices. Revert the client change as a unit to roll back.

Each outcome failed against its own snapshot. An injected write failure preserved the
old JSON after the fix. Two opt-in demos ran back to back. A default run stayed at turn 2
past its previous deadline. The three-turn demo produced four frames and opened the
way for another game after export. Eight invalid configurations never reached creation.
The usual 80-turn example hid both the overshoot and continued play after export.

Passed 15 agent, 6 viewer and 76 multiplayer tests, including a forced Gradle test rerun.
Built the HTML replay from an output path with spaces. The 80-turn persona game had 15
offline rounds. No external models, full core suite, mobile or desktop build. Force-kill
or network loss can still leave a seat present until timeout. The close flag ends the
whole demo game and is off by default.

Review of [PR #8](https://github.com/Marcandy/Unciv-mp/pull/8) found that replacing a
symbolic link left its target stale. A relative-link test failed on the first PR commit.
Resolve the target before choosing the temporary directory and replacing the file.

### Cycle 9, 2026-12-27

Live Tiny games on master, baseline green. In order of impact and evidence below.

| Snapshot | Tier | Failure, proposed boundary and control |
| --- | --- | --- |
| c9-1 | A | Autoplay with `turns=two` advanced ten rounds. Zero and negative counts disconnected players. Require one explicit count in 1–1000 before changing presence. Check normal offline play and paused timer. |
| c9-2 | A | Two requests for two rounds from turn zero reached turn four. Check optional expectedTurn on the game thread before leaving seats. Verify retry, stale after restart and intentional consecutive advances. |
| c9-3 | A | A note carrying the settler id stopped AI founding. A research order carried stray private text into an ally's brief. Retain only the fields used by each accepted action, including on journal restore. Compare a real hold and a private note. |
| c9-4 | A | England saw a Warrior and Settler on one tile. America saw the shared tile but counted only the Warrior. Include every unit allowed by the engine view, keep the first-unit fields and verify fog. |

HB-2 (more player orders) and HB-1 (team communication) still require owner decisions.
Use existing validators, DTOs and clients. Roll back server and client together. No engine save changes.

Six regression tests. Five failed on the old code. The new autoplay argument was tested
before and after over HTTP. After restart, the old retry consumed the next plan on turns
2 and 3. Now it conflicts at turn 2 with Mining intact. Eight bad count cases preserved
the plan and presence. Note and research allowed Washington to be founded, hold prevented it.
The manual vision test counted both units and hid both under fog. With AI movement, the live
brief correctly counted a third unit, a city-state Spearman. The city-state name varies.

Passed 76 multiplayer, 3 Python and 6 viewer tests plus an 80-turn persona game including
15 offline turns. No full core, mobile, desktop or external model run. Autoplay now requires
an explicit count. Retry protection requires expectedTurn. Historical replay files stay as written.

### Cycle 8, 2026-12-27

Ranked from live Tiny games on master. Baseline passed. Use the existing journal and optional
fields so old plans and clients work. No engine or save changes. Revert client and server together.

| Snapshot | Tier | Evidence, decision and control |
| --- | --- | --- |
| c8-1 | A | Repeating a POST queued two Scouts. A stale replacement lost a Worker. Identical units can be intentional, so guard submit and commit by turn and optional seat revision. Count journaled batches even after replacement. Verify restart, legacy repeats and fresh edits. |
| c8-2 | A | A second commit disabling AI got success but AI founded Washington. Keep first commit final, reject conflicting retries and show the choice even for empty plans. Exact retries must still work after restart. |
| c8-3 | B | Separate Worker and Scout batches looked identical to a single batch in the view but built in reverse order. Keep the flat list for compatibility and show accepted batches in the owner's view and brief. Verify resolved queues, replacement and privacy. |

HB-2 (more unit actions) and HB-1 (team messages) remain blocked on product decisions.
Each pair of new tests failed against its own snapshot and passed with the change.
70 multiplayer, 3 Python and 6 viewer tests passed. Live HTTP testing raced four copies of
one guarded request. One succeeded. Three conflicted. A stale clear and commit also conflicted.
Two restarts preserved the separate batches, Scout priority and manual commitment.
A blocked save recovered exactly once. A separate two-seat game completed 40 rounds.
Testing only one submission per turn missed the priority ambiguity and same-turn races.
Clients must pass both guards to detect stale edits. The view repeats accepted orders to
preserve the original flat list. No full core, Android, desktop, external MCP or model run.

### Cycle 7, 2026-12-27

| ID | Tier | Reproduction and outcome |
| --- | --- | --- |
| c7-1 | A | The current server produced NaN chart values. The viewer now measures seat and turn work separately and preserves the old demo's masking times. |
| c7-2 | A | Losing frame 1 dated a turn 1 order as turn 0. A history with no frames crashed. Playback now uses recorded turns, flags gaps and handles empty histories. |
| c7-3 | B | Mining was absent without reasoning. New admin frames include order results independently of reasoning and exclude private note orders. |
| c7-4 | B | A generic offline message gave no seat name. Per-frame modes now distinguish Germany's AI coverage from America's plan and England's later entry. |

Each change failed its acceptance case on the corresponding snapshot and passed after the fix.
The combined run passed 63 multiplayer, 3 agent and 5 viewer tests. Live Tiny game, exact frame
comparison after restart and offline Chrome checks for mixed seats, missing frames and no frames.
The bundled demo alone masked the timing mismatch. Historical exports lack per-seat modes and cannot
reconstruct lost orders. No new dependencies. No full core, Android, desktop or external model run.

Review of ad81c322d exposed a missing final frame. A two-turn game appeared to have only one turn.
The first PR commit failed both new regression tests. New exports pair the durable savedTurn with a
snapshot of the frame list. The viewer preserves the last recorded map and flags the missing frame.
After review, 64 Kotlin, 3 Python and 6 viewer tests passed.

Files include GameHost, Protocol, OrdersTest, viewer template and demo, viewer.test.js, check config
and mpserver README. Roll back the viewer and additive fields together if needed. Existing frames
decode without the new field. Previous six cycles merged in [PR #4](https://github.com/Marcandy/Unciv-mp/pull/4).

### Adversarial review of PR #4, 2026-12-27

Restarting while a save was blocked restored the pending commit but lost the previous turn's results.
GameStore now keeps the result matching the durable save even after repeated retries. The new test failed on
the first PR commit. Also moved seat validation and the authorized action into one game-thread operation
so reassignment cannot intervene. Rechecked the old token on six routes, the new seat's plan, private
results, restart, replay failure and 40 two-seat rounds over HTTP. All 60 Kotlin and 3 Python tests passed.

### Cycle 6, 2026-12-26

**c6-1 A verified.** With save.txt.tmp blocked for 2.4 s, one commit reached turn 5. The scheduler
was running the engine again on each failed write. GameHost now retries persistence of the resolved
round even with no players present. While pending, the summary stays on the published turn without
a deadline and Main returns HTTP 503 for unavailable views and writes. The prior journal remains
available for restart. An interrupted process can still re-resolve the round from that journal.

Files in mpserver: GameHost.kt, Main.kt, RoundTest.kt, README.md. Snapshot failed at turn 3 instead
of 1 after two retries. Diff reviewed, 58 Kotlin and 3 Python tests passed. Live HTTP: blocked save,
503 on commit, view, brief, submit and autoplay, summary held turn 0. After unblocking and restart,
turn 1 with one result and two frames. Separate 40-round two-seat control passed before and after.
Unexpected finding from cycle 5: fixing the replay append did not cover failure before the game save.
Recorded the storage check in learned.md. No dependencies. Three slots empty. No Android, desktop,
Huge benchmark, external model, MCP runtime or full core suite this run.

### Cycle 5, 2026-12-26

| ID | Tier | Outcome and before/after evidence | Files |
| --- | --- | --- | --- |
| c5-1 | A | America committed without delegation. After restart Germany alone returned. America used to found Washington under AI, now stays in PLAN and AI takes over next round. | GameHost, RoundTest |
| c5-2 | A | Build Scout, buy Scout, build Warrior left an older Water Mill first. Warrior now first. Buying an older build leaves the new order intact. | IntentValidator, OrdersTest |
| c5-3 | A | Failed replay append caused HTTP 500 and repeated the committed plan. Now the round closes normally and the next frame survives a torn line. Missing frames can leave gaps after restart. | GameStore, RoundTest |
| c5-4 | B | Two turns later only Mining and Worker showed. After restart the owner now sees Archery and Scout coming next in the JSON view and brief. | Protocol, MaskedView, OrdersTest |

All four verified with red against each snapshot, combined checks, diff review and a live Tiny HTTP walk.
Updated mpserver/README.md. No dependencies or upstream changes. Earlier restart tests had reconnected
both seats, masking the delegation problem. Older queue items exposed the stale insertion position.
Tested both cases with controls. Android, desktop, real MCP and paid model calls outside this run.

### Cycle 4, 2026-12-26

**c4-1 A verified.** A delayed strategist can no longer submit or commit for the wrong round.
Tiny live game, 2 s timer, 3.2 s simulated decision. Before, replay frame 2 held Rome's turn 0 decision.
After, the bot discarded it and frame 2 held turn 1's decision. Frames through turn 4 matched.
Both late submission and late commit tests failed on the snapshot. The on-time control passed.
Combined Top Four check passed. Reviewed diff. The first test counted writes and missed stale content,
so it now compares the actual decision with the turn that received it.

Changed mpserver/agents/{client,strategist,mcp_server,test_strategist}.py, mpserver/README.md and
.top-four/config.json (Python unittest discovery). No new dependency. MCP tools accept optional
expected_turn for compatibility. Live HTTP checks using stub MCP registration rejected both stale calls
and accepted current orders. Clients omitting the turn remain unguarded. No real MCP transport, paid
model, Android or desktop run. Three slots empty. No new practice added.

### Cycle 3, 2026-12-25

| ID | Tier | Outcome | Seen before | Proof |
| --- | --- | --- | --- | --- |
| c3-1 | B | Teammates see each other's planned orders, enemies do not | Nothing a teammate planned was visible | red, control for enemy and private notes |
| c3-2 | B | The host can reissue a seat token or give an AI civ to a late joiner | No endpoint; 403 for any AI civ | HTTP walk before and after, `RegistryTest` (needs a new entry point, so no `red`) |

Files: `GameHost`, `GameStore`, `Main`, `MaskedView`, `Protocol`, `OrdersTest`, `RegistryTest`, `README.md`, `agents/client.py`.
Two slots empty. Dropped after checking: "the unit list hides strong units" (all offered at turns 116 and 176).
Found by the walk: the Python client could not play a civ with a space in its name ("The Netherlands"); fixed with c3-2.
Combined walk: 150 rounds of random orders, 0 errors; Huge 8v8 with a late joiner at turn 60.

### Cycle 2, 2026-12-25

| ID | Tier | Outcome | Seen before | Proof |
| --- | --- | --- | --- | --- |
| c2-1 | A | AI help leaves the player's builds and gold alone; new `upgrade` order | 5 of 14 accepted builds replaced in the same round | red: `Monument` became `Warrior`, 45 gold spent; walk after: 0 of 12 replaced |
| c2-2 | B | A player sees and can replace the plan of the open round | View had no plan | red: `[old, new]` instead of `[new]` |
| c2-3 | B | The host can start the next game once one is won or closed | 409 for ever, also after a restart | HTTP walk before and after, `RegistryTest` (needs new entry points, so no `red`) |
| c2-4 | B | Results, replay and shared vision survive a restart | `lastOrders` 1 -> 0, frames 2 -> 0 | red on the restart test; walk after: 1 -> 1, 2 -> 2 |

Files: `GameHost`, `GameStore` (new `result.json`, `frames.jsonl`, `closed` next to the save), `Main`, `MaskedView`, `Protocol`,
`UnitOrders`, `OrdersTest`, new `RegistryTest`, `README.md`, `agents/client.py`, `agents/mcp_server.py`. No upstream files, no libraries.

Prediction vs result: both suspicions from cycle 1 were real. Missed in discovery and found by a strict test: after a restart a seat
lost its teammates' vision until the next round (68 visible tiles became 33), fixed in c2-4.
Combined walk: 150 rounds of random orders, 0 errors. Not tested: MCP server (`mcp` package not installed), Android, desktop.

### Cycle 1, 2026-12-25

Evidence: live server, Tiny 2v2, America and Germany as API seats, 73 rounds over HTTP.

| ID | Tier | Outcome | Seen before | Proof |
| --- | --- | --- | --- | --- |
| c1-1 | A | Each seat reads what happened to its own orders, and only its own | Germany's commit reply held America's orders; America got nothing | red: keys `[America, Germany]` instead of `[Germany]` |
| c1-2 | A | Builds and research run in the order listed | `Monument, Scout, Worker` built Worker; second tech replaced the first | red: `[Warrior, Scout, Monument]` |
| c1-3 | A | Orders to units: move, attack, foundCity, hold | No unit intent; without AI help no first city | red on all 4 unit tests |
| c1-4 | A | Orders to adopt policies and buy with gold | 304 gold unspent at turn 73, no policies | red on the spending test |

Files: `GameHost`, `IntentValidator`, `MaskedView`, `Protocol`, new `UnitOrders.kt`, new `OrdersTest.kt`, `README.md`, `agents/mcp_server.py`.
`RoundTest.restartKeepsAcknowledgedPlansAndCommits` changed on purpose: it read America's results from Germany's reply, which was the leak.
No new libraries. No upstream files touched.

Combined walk: 132 rounds, 2 seats, random valid orders of every kind over HTTP, 0 errors. Huge 8v8 at turn 110: view 20-36 ms
(306-319 KB), 17 move orders checked in 49-62 ms, about 0.5 s server time per round.

Prediction vs result
- Spending did not raise America's score in the walk (186 at turn 73 both times). The scripted player spent badly; the outcome is
  that a player *can* spend, not that it wins.
- Wasted: about 10 minutes on `core` recompiling (fixed: check builds in a fixed folder) and one wait on output my own filter had removed.
- Not tested: air units, nukes, capturing a city by order, the MCP server itself, Android and desktop builds.
- No practice added to `learned.md`.
