import tempfile
import unittest
from unittest.mock import patch

import client
import strategist


class StrategistTest(unittest.TestCase):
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
