"""Exercise MCP schema validation and the actual seat client, replacing only HTTP."""
import importlib.util
import os
import unittest
from unittest.mock import patch

import client


@unittest.skipUnless(importlib.util.find_spec("mcp"), "install the optional MCP SDK to test the seat tools")
class SeatToolTest(unittest.IsolatedAsyncioTestCase):
    @classmethod
    def setUpClass(cls):
        with patch.dict(os.environ, GAME_ID="game", SEAT="The Netherlands", SEAT_TOKEN="seat-only"):
            import mcp_server
        cls.server = mcp_server.server

    def setUp(self):
        self.request = self.enterContext(patch.object(client, "_req", return_value={"turn": 3}))

    async def test_clear_replaces_the_viewed_plan(self):
        await self.server.call_tool("submit_intents", {
            "intents": [], "replace": True, "expected_turn": 3, "expected_revision": 2,
        })
        self.request.assert_called_once_with("POST", "/games/game/intents", {
            "civ": "The Netherlands", "intents": [], "reasoning": "", "replace": True,
            "expectedTurn": 3, "expectedRevision": 2,
        }, token="seat-only")

    async def test_default_submission_appends(self):
        orders = [{"type": "research", "tech": "Mining"}]
        await self.server.call_tool("submit_intents", {"intents": orders, "reasoning": "Expand"})
        body = self.request.call_args.args[2]
        self.assertIs(body["replace"], False)
        self.assertEqual(orders, body["intents"])
        self.assertEqual("Expand", body["reasoning"])

    async def test_conflicts_tell_the_caller_to_refresh_without_retrying(self):
        from mcp.server.mcpserver.exceptions import ToolError

        self.request.side_effect = client.Conflict("private detail")
        for tool, arguments in (("submit_intents", {"intents": []}), ("end_turn", {})):
            with self.subTest(tool=tool):
                self.request.reset_mock()
                with self.assertRaises(ToolError) as result:
                    await self.server.call_tool(tool, arguments)
                self.assertIn("409", str(result.exception))
                self.assertIn("get_view", str(result.exception))
                self.assertNotIn("private detail", str(result.exception))
                self.request.assert_called_once()

    async def test_wait_or_leave_uses_the_selected_seat(self):
        tools = {tool.name for tool in await self.server.list_tools()}
        self.assertTrue({"wait_for_turn", "leave_seat"} <= tools, tools)
        await self.server.call_tool("wait_for_turn", {"after": 3})
        self.request.assert_called_once_with(
            "GET", "/games/game/wait?after=3&civ=The%20Netherlands", token="seat-only")
        self.request.reset_mock()
        await self.server.call_tool("leave_seat", {})
        self.request.assert_called_once_with(
            "POST", "/games/game/presence/The%20Netherlands?present=false", {}, token="seat-only")

    async def test_unknown_arguments_never_silently_drop_a_guard_or_choice(self):
        from mcp.server.mcpserver.exceptions import ToolError

        for tool, arguments, field in (
            ("submit_intents", {"intents": [], "replace": True, "expectedRevision": 1}, "expected_revision"),
            ("end_turn", {"delegateRest": False}, "delegate_rest"),
            ("leave_seat", {"civ": "other"}, "no arguments"),
        ):
            with self.subTest(tool=tool):
                with self.assertRaisesRegex(ToolError, field):
                    await self.server.call_tool(tool, arguments)
        self.request.assert_not_called()

    async def test_manual_commit_preserves_revision_and_disables_ai(self):
        await self.server.call_tool("end_turn", {"expected_turn": 3, "expected_revision": 2, "delegate_rest": False})
        self.request.assert_called_once_with("POST", "/games/game/commit", {
            "civ": "The Netherlands", "delegateRest": False, "expectedTurn": 3, "expectedRevision": 2,
        }, token="seat-only")

    async def test_default_still_delegates(self):
        await self.server.call_tool("end_turn", {})
        self.assertIs(self.request.call_args.args[2]["delegateRest"], True)
