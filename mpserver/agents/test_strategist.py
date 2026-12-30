import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import client
import strategist


class StrategistTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.out = Path(tmp.name) / "a replay.json"
        self.create = Mock(return_value={"gameId": "demo", "Rome": "token"})
        self.seat = Mock(game_id="demo")
        self.seat.view.side_effect = [{"turn": 0}, {"turn": 1}]
        self.seat.submit.return_value = {"results": []}
        self.seat.end_turn.return_value = {"round": None, "turn": 0}
        self.seat.wait.return_value = {"turn": 1}
        self.export = Mock(return_value={"savedTurn": 1})

    def demo(self, *args):
        with patch.multiple(strategist, create_game=self.create, Seat=Mock(return_value=self.seat),
                            persona_policy=Mock(return_value=([], "test")), replay=self.export), \
                patch("sys.argv", ["demo", "--turns", "1", "--policy", "persona", "--out", str(self.out), *args]):
            strategist.main()

    def test_interrupted_export_preserves_previous_replay(self):
        self.out.write_text("previous")

        def interrupted(data, stream, **kwargs):
            stream.write("{")
            raise OSError("interrupted")

        with patch.object(json, "dump", interrupted), self.assertRaisesRegex(OSError, "interrupted"):
            self.demo()
        self.assertEqual("previous", self.out.read_text())
        self.assertEqual([self.out], list(self.out.parent.iterdir()))

    def test_export_creates_missing_parent(self):
        self.out = self.out.parent / "new folder" / self.out.name
        self.demo()
        self.assertEqual({"savedTurn": 1, "policy": "persona"}, json.loads(self.out.read_text()))

    def test_success_replaces_existing_replay(self):
        self.out.write_text("previous")
        self.demo()
        self.assertEqual(1, json.loads(self.out.read_text())["savedTurn"])

    def test_replacing_replay_keeps_relative_symlink_and_updates_target(self):
        dest = self.out.parent / "archive" / "current.json"
        dest.parent.mkdir()
        dest.write_text("previous")
        self.out.symlink_to(dest.relative_to(self.out.parent))
        self.demo()
        self.assertTrue(self.out.is_symlink())
        self.assertEqual(1, json.loads(dest.read_text())["savedTurn"])
        self.assertEqual([dest], list(dest.parent.iterdir()))

    def test_demo_leaves_before_export_by_default(self):
        def export(game_id):
            self.seat.presence.assert_called_once_with(False)
            return {"savedTurn": 1}

        self.export.side_effect = export
        with patch.object(strategist, "close_game") as close:
            self.demo()
            close.assert_not_called()

    def test_opt_in_close_only_after_replay_is_published(self):
        def verify_replay(game_id):
            self.assertEqual(1, json.loads(self.out.read_text())["savedTurn"])

        with patch.object(strategist, "close_game", side_effect=verify_replay) as close:
            self.demo("--close-on-success")
            close.assert_called_once_with("demo")

    def test_failed_export_keeps_game_even_if_close_requested(self):
        with patch.object(strategist, "close_game") as close, patch("os.replace", side_effect=OSError("full")):
            with self.assertRaisesRegex(OSError, "full"):
                self.demo("--close-on-success")
            close.assert_not_called()
        self.seat.presence.assert_called_once_with(False)
        self.assertEqual([], list(self.out.parent.iterdir()))

    def test_interrupted_decision_leaves_rome(self):
        self.seat.submit.side_effect = KeyboardInterrupt()
        with self.assertRaises(KeyboardInterrupt):
            self.demo()
        self.seat.presence.assert_called_once_with(False)
        self.export.assert_not_called()
        self.assertFalse(self.out.exists())

    def test_offline_window_cannot_run_past_requested_end(self):
        rounds = [{"turn": t, "timings": {"aiMs": 3}} for t in (1, 2)]
        with patch.object(strategist, "autoplay", return_value=rounds) as advance:
            self.demo("--turns", "3", "--offline-at", "1", "--offline-turns", "8")
        advance.assert_called_once_with("demo", 2, expected_turn=1)
        self.seat.end_turn.assert_called_once_with(expected_turn=0)

    def test_resumes_after_short_offline_window(self):
        self.seat.view.side_effect = [{"turn": t} for t in (0, 1, 2, 3)]
        with patch.object(strategist, "autoplay", return_value=[{"turn": 1, "timings": {"aiMs": 3}}]) as advance:
            self.demo("--turns", "3", "--offline-at", "1", "--offline-turns", "1")
        advance.assert_called_once_with("demo", 1, expected_turn=1)
        self.seat.end_turn.assert_called_with(expected_turn=2)

    def test_eliminated_rome_exports_instead_of_trying_another_commit(self):
        self.seat.view.side_effect = [{"turn": 0}, {"turn": 1, "eliminated": True}]
        self.seat.end_turn.side_effect = [self.seat.end_turn.return_value, client.Conflict("Rome is eliminated")]
        self.demo("--turns", "8", "--every", "3")
        self.seat.end_turn.assert_called_once_with(expected_turn=0)
        self.export.assert_called_once_with("demo")

    def test_conflict_on_older_server_checks_summary_for_victory(self):
        self.seat.view.side_effect = [{"turn": 0}, {"turn": 0}]
        self.seat.submit.side_effect = client.Conflict("game is over")
        self.seat.wait.return_value = {"turn": 0, "winningTeam": "Axis"}
        self.demo("--turns", "8")
        self.seat.wait.assert_called_once_with(-1)
        self.seat.end_turn.assert_not_called()
        self.export.assert_called_once_with("demo")

    def test_same_turn_conflict_without_a_winner_still_fails(self):
        self.seat.view.side_effect = [{"turn": 0}, {"turn": 0, "winningTeam": None}]
        self.seat.submit.side_effect = client.Conflict("plan changed")
        with self.assertRaisesRegex(client.Conflict, "plan changed"):
            self.demo("--turns", "8")
        self.export.assert_not_called()

    def test_offline_victory_stops_decisions(self):
        victory = {"turn": 1, "timings": {"aiMs": 3}, "winningTeam": "Axis"}
        with patch.object(strategist, "autoplay", return_value=[victory]):
            self.demo("--turns", "8", "--offline-at", "1", "--offline-turns", "2")
        self.seat.end_turn.assert_called_once_with(expected_turn=0)
        self.export.assert_called_once_with("demo")

    def test_invalid_options_fail_before_creating_the_only_game(self):
        self.create.side_effect = AssertionError("invalid arguments reached game creation")
        with patch.dict(os.environ, {"ANTHROPIC_API_KEY": ""}), patch("sys.stderr"):
            for flag, value in (("--every", "0"), ("--every", "-1"), ("--turns", "-2"),
                                ("--offline-at", "-1"), ("--offline-turns", "0"),
                                ("--offline-turns", "1001"), ("--policy", "persnoa"),
                                ("--policy", "claude")):
                with self.subTest(flag=flag, value=value):
                    with self.assertRaises(SystemExit) as result:
                        self.demo(flag, value)
                    self.assertEqual(2, result.exception.code)
        self.create.assert_not_called()
        self.assertEqual([], list(self.out.parent.iterdir()))

    def play(self, delay=None):
        turn = 0
        writes = []

        def write(kind, expected_turn):
            nonlocal turn
            if turn == 0 and kind == delay:
                turn += 1  # timer sealed the viewed round before this request arrived
            if expected_turn is not None and expected_turn != turn:
                raise client.Conflict("stale")
            writes.append((kind, turn))

        class Seat:
            def presence(self, present):
                pass

            def view(self):
                return {"turn": turn}

            def brief(self):
                return f"Turn {turn}."

            def submit(self, intents, reasoning, expected_turn=None):
                write("submit", expected_turn)
                if reasoning != f"Turn {turn}.":
                    raise AssertionError(f"stale decision {reasoning} accepted on turn {turn}")
                return {"results": []}

            def end_turn(self, expected_turn=None):
                nonlocal turn
                write("commit", expected_turn)
                turn += 1
                return {"round": None, "turn": turn - 1}

            def wait(self, after):
                return {"turn": turn, "winningTeam": None}

        with tempfile.TemporaryDirectory() as tmp, patch.multiple(
            strategist, Seat=lambda *args: Seat(), create_game=lambda **kw: {"gameId": "g", "Rome": "r"},
            persona_policy=lambda brief, view: ([], brief), replay=lambda game: {}
        ), patch("sys.argv", ["demo", "--turns", "2", "--every", "1", "--policy", "persona", "--out", tmp + "/out"]):
            strategist.main()
        return writes

    def test_late_decision_replans(self):
        self.assertEqual([("submit", 1), ("commit", 1)], self.play("submit"))

    def test_late_commit_does_not_seal_next_round(self):
        self.assertEqual([("submit", 0), ("submit", 1), ("commit", 1)], self.play("commit"))

    def test_on_time(self):
        self.assertEqual([("submit", 0), ("commit", 0), ("submit", 1), ("commit", 1)], self.play())
