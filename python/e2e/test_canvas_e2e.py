"""E2E tests for canvas RPCs."""

from __future__ import annotations

import asyncio
import json
import pathlib
from uuid import uuid4

import pytest

from copilot import (
    CanvasAction,
    CanvasActionContext,
    CanvasCloseContext,
    CanvasDeclaration,
    CanvasHandler,
    CanvasOpenContext,
    CanvasProviderIdentity,
)
from copilot.rpc import (
    CanvasActionInvokeRequest,
    CanvasCloseRequest,
    CanvasOpenRequest,
    CanvasProviderOpenResult,
)
from copilot.session import CopilotSession, PermissionHandler
from copilot.tools import ToolResult

from .testharness import E2ETestContext

pytestmark = pytest.mark.asyncio(loop_scope="module")


class _CounterCanvasHandler(CanvasHandler):
    def __init__(self) -> None:
        self.open_calls: list[CanvasOpenContext] = []
        self.action_calls: list[CanvasActionContext] = []
        self.close_calls: list[CanvasCloseContext] = []

    async def on_open(self, ctx: CanvasOpenContext) -> CanvasProviderOpenResult:
        self.open_calls.append(ctx)
        return CanvasProviderOpenResult(
            url="https://example.test/counter",
            title="Counter Canvas",
            status="ready",
        )

    async def on_close(self, ctx: CanvasCloseContext) -> None:
        self.close_calls.append(ctx)

    async def on_action(self, ctx: CanvasActionContext) -> dict[str, int]:
        self.action_calls.append(ctx)
        return {"newValue": 42}


def _counter_canvas() -> CanvasDeclaration:
    return CanvasDeclaration(
        id="counter",
        display_name="Counter",
        description="A simple counter canvas for e2e testing",
        input_schema={
            "type": "object",
            "properties": {"startValue": {"type": "number"}},
        },
        actions=[
            CanvasAction(
                name="increment",
                description="Increment the counter",
                input_schema={
                    "type": "object",
                    "properties": {"amount": {"type": "number"}},
                },
            )
        ],
    )


async def _create_counter_session(
    ctx: E2ETestContext,
) -> tuple[_CounterCanvasHandler, CopilotSession]:
    handler = _CounterCanvasHandler()
    session = await ctx.client.create_session(
        permissions={"on_request": PermissionHandler.approve_all},
        canvases={"definitions": [_counter_canvas()], "handler": handler},
    )
    return handler, session


class TestCanvasRpc:
    async def test_should_round_trip_canvas_open(self, ctx: E2ETestContext):
        handler, session = await _create_counter_session(ctx)
        try:
            declared = await session.rpc.canvas.list()
            assert len(declared.canvases) == 1
            assert declared.canvases[0].canvas_id == "counter"
            assert declared.canvases[0].display_name == "Counter"
            assert declared.canvases[0].description == "A simple counter canvas for e2e testing"

            result = await session.rpc.canvas.open(
                CanvasOpenRequest(
                    canvas_id="counter",
                    instance_id="counter-1",
                    input={"startValue": 10},
                )
            )

            assert result.url == "https://example.test/counter"
            assert result.title == "Counter Canvas"
            assert result.status == "ready"
            assert len(handler.open_calls) == 1
            assert handler.open_calls[0].canvas_id == "counter"
            assert handler.open_calls[0].instance_id == "counter-1"
            assert handler.open_calls[0].input == {"startValue": 10}

            open_list = await session.rpc.canvas.list_open()
            assert len(open_list.open_canvases) == 1
            assert open_list.open_canvases[0].instance_id == "counter-1"
        finally:
            await session.disconnect()

    async def test_should_invoke_canvas_action_and_close(self, ctx: E2ETestContext):
        handler, session = await _create_counter_session(ctx)
        try:
            await session.rpc.canvas.open(
                CanvasOpenRequest(
                    canvas_id="counter",
                    instance_id="counter-2",
                    input={},
                )
            )

            result = await session.rpc.canvas.action.invoke(
                CanvasActionInvokeRequest(
                    action_name="increment",
                    instance_id="counter-2",
                    input={"amount": 5},
                )
            )

            assert result == {"result": {"newValue": 42}}
            assert len(handler.action_calls) == 1
            assert handler.action_calls[0].canvas_id == "counter"
            assert handler.action_calls[0].instance_id == "counter-2"
            assert handler.action_calls[0].action_name == "increment"
            assert handler.action_calls[0].input == {"amount": 5}

            await session.rpc.canvas.close(CanvasCloseRequest(instance_id="counter-2"))
            assert len(handler.close_calls) == 1
            assert handler.close_calls[0].canvas_id == "counter"
            assert handler.close_calls[0].instance_id == "counter-2"
            open_list = await session.rpc.canvas.list_open()
            assert open_list.open_canvases == []
        finally:
            await session.disconnect()

    async def test_should_invoke_canvas_action_returning_a_tool_result(self, ctx: E2ETestContext):
        class _ToolResultCanvasHandler(_CounterCanvasHandler):
            async def on_action(self, ctx: CanvasActionContext) -> ToolResult:
                self.action_calls.append(ctx)
                return ToolResult(text_result_for_llm="count is 42")

        handler = _ToolResultCanvasHandler()
        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all},
            canvases={"definitions": [_counter_canvas()], "handler": handler},
        )
        try:
            await session.rpc.canvas.open(
                CanvasOpenRequest(canvas_id="counter", instance_id="counter-3", input={})
            )

            result = await session.rpc.canvas.action.invoke(
                CanvasActionInvokeRequest(
                    action_name="increment",
                    instance_id="counter-3",
                    input={"amount": 5},
                )
            )

            assert result == {
                "result": {"textResultForLlm": "count is 42", "resultType": "success"}
            }
            assert len(handler.action_calls) == 1
        finally:
            await session.disconnect()

    async def test_should_provide_live_session_on_retained_canvas_resume(self, ctx: E2ETestContext):
        provider = CanvasProviderIdentity(id="python-sdk:e2e-resume", name="Python Resume E2E")

        class _LiveContextHandler(CanvasHandler):
            def __init__(self) -> None:
                self.opened_event = asyncio.Event()
                self.open_sessions: list[CopilotSession] = []
                self.open_cwds: list[str | None] = []
                self.open_listed_canvas_ids: list[str] = []
                self.action_sessions: list[CopilotSession] = []
                self.close_sessions: list[CopilotSession] = []
                self._unsubscribe = None

            async def on_open(self, ctx: CanvasOpenContext) -> CanvasProviderOpenResult:
                def _on_event(event) -> None:
                    if event.type.value == "session.canvas.opened":
                        self.opened_event.set()

                self._unsubscribe = ctx.session.on(_on_event)
                self.open_sessions.append(ctx.session)
                self.open_cwds.append(ctx.working_directory)
                _ = ctx.session.workspace_path
                listed = await ctx.session.rpc.canvas.list()
                self.open_listed_canvas_ids.extend(c.canvas_id for c in listed.canvases)
                return CanvasProviderOpenResult(
                    url="https://example.test/counter-resumed",
                    title="Resumed Counter",
                    status="ready",
                )

            async def on_action(self, ctx: CanvasActionContext) -> dict[str, object]:
                self.action_sessions.append(ctx.session)
                return {
                    "sessionId": ctx.session.session_id,
                    "cwd": ctx.working_directory,
                }

            async def on_close(self, ctx: CanvasCloseContext) -> None:
                self.close_sessions.append(ctx.session)
                if self._unsubscribe is not None:
                    self._unsubscribe()
                    self._unsubscribe = None

        session_id = str(uuid4())
        start_id = str(uuid4())
        record_id = str(uuid4())
        session_dir = pathlib.Path(ctx.home_dir) / "session-state" / session_id
        session_dir.mkdir(parents=True, exist_ok=True)
        seeded_events = [
            {
                "id": start_id,
                "parentId": None,
                "timestamp": "2024-01-01T00:00:00.000Z",
                "type": "session.start",
                "data": {
                    "sessionId": session_id,
                    "version": 1,
                    "producer": "copilot-agent",
                    "copilotVersion": "0.0.0",
                    "startTime": "2024-01-01T00:00:00.000Z",
                },
            },
            {
                "id": record_id,
                "parentId": start_id,
                "timestamp": "2024-01-01T00:00:01.000Z",
                "type": "session.canvas.recorded",
                "data": {
                    "extensionId": provider.id,
                    "canvasId": "counter",
                    "instanceId": "retained-py-1",
                    "title": "Retained",
                    "input": {"startValue": 1},
                },
            },
        ]
        (session_dir / "events.jsonl").write_text(
            "".join(json.dumps(evt) + "\n" for evt in seeded_events),
            encoding="utf-8",
        )

        resumed_handler = _LiveContextHandler()
        resumed = await ctx.client.resume_session(
            session_id,
            working_directory=ctx.work_dir,
            permissions={"on_request": PermissionHandler.approve_all},
            canvases={
                "definitions": [_counter_canvas()],
                "handler": resumed_handler,
                "provider": provider,
            },
        )
        try:
            await asyncio.wait_for(resumed_handler.opened_event.wait(), timeout=10.0)
            action_result = await resumed.rpc.canvas.action.invoke(
                CanvasActionInvokeRequest(
                    action_name="increment",
                    instance_id="retained-py-1",
                    input={"amount": 1},
                )
            )
            assert action_result == {"result": {"sessionId": session_id, "cwd": ctx.work_dir}}
            await resumed.rpc.canvas.close(CanvasCloseRequest(instance_id="retained-py-1"))

            assert resumed_handler.open_sessions == [resumed]
            assert resumed_handler.open_cwds == [ctx.work_dir]
            assert "counter" in resumed_handler.open_listed_canvas_ids
            assert resumed_handler.action_sessions == [resumed]
            assert resumed_handler.close_sessions == [resumed]
            assert resumed.workspace_path is not None
        finally:
            await resumed.disconnect()
