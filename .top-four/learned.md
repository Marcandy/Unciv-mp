# Checks earned here

- For round persistence changes, block one output path at a time in a scratch game, let the scheduler tick
  twice, then restore writes and restart. Check that one commit advances exactly one turn and the next plan
  is empty. A failed replay append carried the old plan into the next round in cycle 5. A failed save advanced
  five turns in cycle 6. The healthy two-seat control advanced once per pair of commits for 40 rounds.
