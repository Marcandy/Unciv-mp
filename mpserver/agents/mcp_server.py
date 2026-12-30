"""MCP server exposing one game seat, so any MCP client (Claude Code, Claude Desktop, other agents)
can play a civ through the same validated intent API as a human client.

Run:  GAME_ID=... SEAT=Rome SEAT_TOKEN=... python3 mcp_server.py
Claude Code:  claude mcp add unciv-seat -e GAME_ID=... -e SEAT=Rome -e SEAT_TOKEN=... -- python3 /path/to/mcp_server.py
"""
import os
import sys
from contextlib import contextmanager

sys.path.insert(0, os.path.dirname(__file__))
from client import Conflict, Seat  # noqa: E402
from mcp.server import MCPServer  # noqa: E402
from mcp.server.mcpserver.exceptions import ToolError  # noqa: E402


class SeatServer(MCPServer):
    async def call_tool(self, name, arguments, context=None):
        # The SDK can discard extra arguments before dispatch, silently losing a turn guard.
        for tool in await self.list_tools():
            if tool.name != name:
                continue
            fields = tool.input_schema["properties"]
            if arguments.keys() - fields.keys():
                allowed = ", ".join(fields) or "no arguments"
                raise ToolError(f"Unknown argument. {name} accepts {allowed}.")
            break
        return await super().call_tool(name, arguments, context)


seat = Seat(os.environ["GAME_ID"], os.environ.get("SEAT", "Rome"), os.environ["SEAT_TOKEN"])

server = SeatServer(
    name="unciv-seat",
    instructions=(
        "You play one civilization. Each turn call get_brief. Stop on victory, elimination or closure. "
        "If you can still plan, decide, call submit_intents, then end_turn. "
        "You set goals and can order single units. The AI handles the rest unless you end_turn with delegate_rest=false. "
        "Pass the brief’s turn as expected_turn and plan revision as expected_revision. Use the returned planRevision "
        "for the next call. On conflict refresh the view. If already committed, wait_for_turn with after set "
        "to the committed turn. Only call leave_seat when handing play to the AI."
    ),
)


@server.tool(description="Narrated summary of what your civ knows this turn.")
def get_brief() -> str:
    return seat.brief()


@server.tool(description="Structured masked view: your cities, known civs, explored tiles, build options.")
def get_view() -> dict:
    return seat.view()


@contextmanager
def plan_change():
    try:
        yield
    except Conflict:
        raise ToolError(
            "HTTP 409. Call get_view and check turn, planRevision, plan and committed before acting. "
            "Do not resend orders already present or change a committed plan."
        ) from None


@server.tool(description="Submit intents. Each is {type: research|build|buy|policy|move|attack|foundCity|upgrade|hold|note, "
                         "tech?, city?, item?, policy?, unit?, x?, y?, text?}. The order within one call is the order they run in. "
                         "Append by default. Before committing, use replace=true to discard the earlier plan, even if "
                         "new orders are rejected. Send an empty list with replace=true to clear. Returns results and planRevision.")
def submit_intents(intents: list[dict], reasoning: str = "", expected_turn: int | None = None,
                   expected_revision: int | None = None, replace: bool = False) -> dict:
    with plan_change():
        return seat.submit(intents, reasoning, expected_turn=expected_turn, expected_revision=expected_revision,
                           replace=replace)


@server.tool(description="Commit the plan. Set delegate_rest=false to prevent AI help with unordered units and queues. "
                         "The first commitment locks in this choice. The round may still be waiting for other players.")
def end_turn(expected_turn: int | None = None, expected_revision: int | None = None,
             delegate_rest: bool = True) -> dict:
    with plan_change():
        return seat.end_turn(delegate_rest=delegate_rest, expected_turn=expected_turn, expected_revision=expected_revision)


@server.tool(description="Wait up to 25 seconds for a turn later than the one specified by after. Use after=-1 for an immediate summary. "
                         "This keeps the seat present. Check turn, winningTeam and closed before waiting again.")
def wait_for_turn(after: int) -> dict:
    return seat.wait(after)


@server.tool(description="Mark this seat offline now. This may resolve the round. A commitment remains binding, "
                         "otherwise AI takes over when others play. A new seat request brings you back online.")
def leave_seat() -> dict:
    return seat.presence(False)


if __name__ == "__main__":
    server.run("stdio")
