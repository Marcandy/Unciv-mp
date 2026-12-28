"""Tiny client for the mpserver HTTP API (stdlib only)."""
import json
import os
import urllib.error
import urllib.parse
import urllib.request

BASE = os.environ.get("GAME_URL", "http://127.0.0.1:8090")
# Printed by the server at boot unless MP_ADMIN_TOKEN is set; needed to create games, autoplay and replay.
ADMIN = os.environ.get("MP_ADMIN_TOKEN")


class Conflict(RuntimeError):
    """HTTP 409. Refresh the game state before deciding whether to retry."""


def _req(method, path, body=None, token=None, raw=False, admin=False):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("X-Seat-Token", token)
    if admin and ADMIN:
        req.add_header("X-Admin-Token", ADMIN)
    # Local server: bypass any configured HTTPS proxy.
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=600) as r:
            payload = r.read().decode()
    except urllib.error.HTTPError as e:
        error = Conflict if e.code == 409 else RuntimeError
        raise error(f"{method} {path} -> {e.code}: {e.read().decode()[:500]}") from None
    return payload if raw else json.loads(payload)


class Seat:
    def __init__(self, game_id, civ, token):
        self.game_id, self.civ, self.token = game_id, civ, token
        self.civ_path = urllib.parse.quote(civ)  # "The Netherlands"

    def brief(self):
        return _req("GET", f"/games/{self.game_id}/brief/{self.civ_path}", token=self.token, raw=True)

    def view(self):
        return _req("GET", f"/games/{self.game_id}/view/{self.civ_path}", token=self.token)

    def submit(self, intents, reasoning=None, expected_turn=None, replace=False, expected_revision=None):
        """Send the view's turn and planRevision to reject stale edits. replace drops the earlier plan."""
        return _req("POST", f"/games/{self.game_id}/intents",
                    {"civ": self.civ, "intents": intents, "reasoning": reasoning, "expectedTurn": expected_turn,
                     "replace": replace, "expectedRevision": expected_revision}, token=self.token)

    def end_turn(self, delegate_rest=True, expected_turn=None, expected_revision=None):
        """Commit the planRevision from the last submission or view. A sealing commit returns the round."""
        return _req("POST", f"/games/{self.game_id}/commit",
                    {"civ": self.civ, "delegateRest": delegate_rest, "expectedTurn": expected_turn,
                     "expectedRevision": expected_revision}, token=self.token)

    def wait(self, after):
        """Long-poll until the game passes turn `after`; doubles as this seat's heartbeat."""
        return _req("GET", f"/games/{self.game_id}/wait?after={after}&civ={self.civ_path}", token=self.token)

    def presence(self, present):
        return _req("POST", f"/games/{self.game_id}/presence/{self.civ_path}?present={'true' if present else 'false'}",
                    {}, token=self.token)


def create_game(**kw):
    return _req("POST", "/games", kw, admin=True)


def assign_seat(game_id, civ):
    """New token for a seat, or an AI civ for a player who joins late."""
    return _req("POST", f"/games/{game_id}/seats/{urllib.parse.quote(civ)}", {}, admin=True)


def close_game(game_id):
    """Give up the running game, so the server accepts a new one."""
    return _req("POST", f"/games/{game_id}/close", {}, admin=True)


def autoplay(game_id, turns, expected_turn=None):
    """Use the same starting turn on retries to avoid advancing twice."""
    params = {"turns": turns}
    if expected_turn is not None:
        params["expectedTurn"] = expected_turn
    return _req("POST", f"/games/{game_id}/autoplay?{urllib.parse.urlencode(params)}", {}, admin=True)


def replay(game_id):
    return _req("GET", f"/games/{game_id}/replay", admin=True)
