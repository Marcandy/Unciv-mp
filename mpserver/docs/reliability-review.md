# Multiplayer reliability review

## Goal and architecture

This fork adds authoritative fixed-team multiplayer to Unciv's Kotlin/LibGDX game.
Android and desktop share `core`; `mpserver` boots that same rules engine headlessly.
The phone-client path is the next product milestone, so reliable server boundaries take
priority over new game mechanics that would need product or balance decisions.

Ktor accepts authenticated requests. `GameHost` buffers plans, tracks presence, and seals
rounds when all present players commit or the timer expires. `RoundEngine` resolves
civilizations in seeded, team-interleaved order, with AI covering absent or late seats.
`IntentValidator` checks both submissions and their later application. `MaskedView`
provides per-player information; the full replay requires admin access. `GameStore`
combines atomic round saves with an fsynced per-round journal. All engine operations
belong on one game thread because Unciv uses process-global engine state.

## Five prioritized fixes: plan and adversarial review

### 1. Reject requests targeting a different round

Problem: a delayed commit can commit the next round, and a delayed intent can alter it.
Plan: add optional `expectedTurn` to intent batches and commits; check before journal
writes or plan mutation. Expose the field in the Python client.

Adversarial review: retries after a successful seal must fail, as must future-turn
requests. Repeating a commit within its original round must retain existing semantics.
Old journal records and clients must still decode. Keep the field optional for migration;
this does not protect clients that omit it and is not a general request-id deduplicator.
Tests cover stale and future commits, stale plans, unchanged journal/commit state,
valid current-turn requests, and legacy decoding.

### 2. Validate creation before engine or filesystem mutation

Problem: unknown map sizes silently become Tiny, duplicate seats collapse into a map,
and invalid timers can resolve immediately or overflow interpolation. Bad difficulty or
nation names reach engine setup; randomization can hide bad nation names.
Plan: validate structural settings and timer ranges in `problems()`, enforce validation
at `GameHost.create`, check map names against engine-supported sizes, and check nation/difficulty names against
the loaded base ruleset. Engine-specific validation stays out of the portable wire DTOs.
Use Long intermediate arithmetic for timer interpolation.

Adversarial review: HTTP validation alone misses benchmarks and direct callers. Validation
must precede randomization and store creation. Allow positive decreasing timers and large
valid values rather than inventing product limits. Test invalid input leaves no game
directory, invalid ramp ranges, default settings, endpoints, and overflow-size values.

### 3. Recover torn journal tails without losing subsequent records

Problem: ignoring malformed JSON leaves a torn tail on disk. The next acknowledged
record gets appended onto it and is silently discarded on a second restart. Silently
skipping complete corrupt records also loses acknowledged actions.
Plan: treat newline as the record boundary, parse complete records strictly, truncate
and sync only the unfinished suffix before serving a restored host. Fail startup on
complete-record corruption instead of hiding it and accepting a replacement game.

Adversarial review: never truncate on a parse failure in a complete record. A serialized
JSON object without its final newline is still an unfinished write. Stale complete
records after a newer save must remain filtered by turn. Tests cover two consecutive
restarts with a new append between them, corrupt complete records retained on disk,
and stale entries after save advancement. This preserves the existing save format;
it does not add power-loss directory fsync guarantees or recover arbitrary corruption.

### 4. Exclude eliminated seats from round participation

Problem: authenticated eliminated players still count as present, blocking living
players or making an otherwise unattended game advance.
Plan: use living present seats for waiting/sealing, reject eliminated-player writes,
and preserve their authenticated view access.

Adversarial review: do not use “owns cities” as the life test: turn-zero civilizations
start with settlers. Use the engine's `isAlive()` rule. Test that a dead seat cannot
block a living player's commit, cannot write plans, can still read its view, and cannot
keep an unattended game running. Presence remains connectivity information in summaries.

### 5. Serialize heartbeats and open the timer promptly

Problem: authentication mutates presence on a Ktor thread, racing game-thread round
processing. The first view can report no deadline until the next scheduler tick.
Plan: dispatch authenticated touches to the game thread; a living player's first touch
opens a paused round immediately, without resolving it or extending an active deadline.
Treat the explicit-left sentinel as offline even near epoch zero.

Adversarial review: repeated polling must not extend a round; an eliminated spectator
must not start it. A paused game gets a new deadline when a living player returns.
Tests cover immediate deadlines, repeated heartbeat stability, expiration/pause/resume,
and sentinel handling. Scheduler, commit, and leave retain responsibility for resolution.

## Validation

- Original server suite: 15 tests passed before changes.
- Expanded `./gradlew :mpserver:test`: 25 tests passed, zero failures/errors.
- Live HTTP smoke: invalid creation 400, missing seat token 403, immediate deadline,
  guarded plan/commit 200, stale plan/commit 409 with unchanged next-round state.
- No upstream engine or mobile-client files changed; no save-format migration.
- Existing compiler deprecation warnings remain unrelated to this change.
