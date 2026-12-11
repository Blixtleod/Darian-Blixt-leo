"""Unit tests for the canvas SDK surface."""

from __future__ import annotations

import json
import pathlib
from dataclasses import fields
from datetime import UTC, datetime
from typing import Any, cast
from uuid import uuid4

import pytest

from copilot._jsonrpc import JsonRpcError
from copilot.canvas import (
    CanvasAction,
    CanvasActionContext,
    CanvasCloseContext,
    CanvasDeclaration,
    CanvasError,
    CanvasHandler,
    CanvasOpenContext,
    CanvasSessionContext,
)
from copilot.rpc import (
    CanvasProviderCloseRequest,
    CanvasProviderInvokeActionRequest,
    CanvasProviderOpenRequest,
    CanvasProviderOpenResult,
)
from copilot.session import CopilotSession
from copilot.session_events import (
    SessionCanvasClosedData,
    SessionCanvasOpenedData,
    SessionEvent,
    SessionEventType,
)
from copilot.tools import ToolBinaryResult, ToolResult


def test_canvas_declaration_serializes_camelcase_and_drops_optional():
    decl = CanvasDeclaration(
        id="my-canvas",
        display_name="My Canvas",
        description="Does the thing",
    )
    assert decl.to_dict() == {
        "id": "my-canvas",
        "displayName": "My Canvas",
        "description": "Does the thing",
    }

    action = CanvasAction(name="refresh", description="Refresh the canvas")
    decl.input_schema = {"type": "object"}
    decl.actions = [action]
    assert decl.to_dict() == {
        "id": "my-canvas",
        "displayName": "My Canvas",
        "description": "Does the thing",
        "inputSchema": {"type": "object"},
        "actions": [action.to_dict()],
    }


async def test_default_canvas_handler_on_action_raises_no_handler():
    class StubHandler(CanvasHandler):
        async def on_open(self, ctx: CanvasOpenContext) -> CanvasProviderOpenResult:
            return CanvasProviderOpenResult()

    handler = StubHandler()
    ctx = CanvasActionContext(
        session_id="s",
        extension_id="e",
        canvas_id="c",
        instance_id="i",
        action_name="any",
        session=CopilotSession("s", client=None),
        input=None,
    )
    with pytest.raises(CanvasError) as excinfo:
        await handler.on_action(ctx)
    assert excinfo.value.code == "canvas_action_no_handler"


async def test_register_canvas_handler_wires_generated_canvas_adapter():
    class Handler(CanvasHandler):
        def __init__(self) -> None:
            self.open_calls: list[CanvasOpenContext] = []
            self.close_calls: list[CanvasCloseContext] = []
            self.action_calls: list[CanvasActionContext] = []

        async def on_open(self, ctx: CanvasOpenContext) -> CanvasProviderOpenResult:
            self.open_calls.append(ctx)
            return CanvasProviderOpenResult(
                url="https://canvas.example", title="Hi", status="ready"
            )

        async def on_close(self, ctx: CanvasCloseContext) -> None:
            self.close_calls.append(ctx)

        async def on_action(self, ctx: CanvasActionContext) -> Any:
            self.action_calls.append(ctx)
            return {"echo": ctx.input}

    session = CopilotSession("sess-1", client=None)
    handler = Handler()
    session._register_canvas_handler(handler)

    adapter = session._client_session_apis.canvas
    assert adapter is not None
    assert session._get_canvas_handler() is handler

    open_request = CanvasProviderOpenRequest(
        canvas_id="c",
        extension_id="ext",
        instance_id="i",
        session_id="sess-1",
        input={"q": 1},
        session=CanvasSessionContext(working_directory="/repo"),
    )
    open_result = await adapter.open(open_request)
    assert open_result.to_dict() == {
        "url": "https://canvas.example",
        "title": "Hi",
        "status": "ready",
    }
    assert len(handler.open_calls) == 1
    assert isinstance(handler.open_calls[0], CanvasOpenContext)
    assert handler.open_calls[0].session is session
    assert handler.open_calls[0].canvas_id == "c"
    assert handler.open_calls[0].instance_id == "i"
    assert handler.open_calls[0].input == {"q": 1}
    assert handler.open_calls[0].working_directory == "/repo"

    close_request = CanvasProviderCloseRequest(
        canvas_id="c",
        extension_id="ext",
        instance_id="i",
        session_id="sess-1",
        session=CanvasSessionContext(working_directory="/repo"),
    )
    await adapter.close(close_request)
    assert len(handler.close_calls) == 1
    assert isinstance(handler.close_calls[0], CanvasCloseContext)
    assert handler.close_calls[0].session is session
    assert handler.close_calls[0].working_directory == "/repo"

    action_request = CanvasProviderInvokeActionRequest(
        action_name="refresh",
        canvas_id="c",
        extension_id="ext",
        instance_id="i",
        session_id="sess-1",
        input={"value": 1},
        session=CanvasSessionContext(working_directory="/repo"),
    )
    action_result = await adapter.invoke(action_request)
    assert action_result == {"echo": {"value": 1}}
    assert len(handler.action_calls) == 1
    assert isinstance(handler.action_calls[0], CanvasActionContext)
    assert handler.action_calls[0].session is session
    assert handler.action_calls[0].action_name == "refresh"
    assert handler.action_calls[0].working_directory == "/repo"


def test_canvas_context_fields_cover_wire_requests():
    for ctx_cls, wire_cls in (
        (CanvasOpenContext, CanvasProviderOpenRequest),
        (CanvasCloseContext, CanvasProviderCloseRequest),
        (CanvasActionContext, CanvasProviderInvokeActionRequest),
    ):
        wire_fields = {f.name for f in fields(wire_cls)} - {"session"}
        ctx_fields = {f.name for f in fields(ctx_cls)} - {"session", "working_directory"}
        assert ctx_fields == wire_fields


async def test_early_callback_workspace_path_read_does_not_cache_none():
    early_paths: list[pathlib.Path | None] = []

    class WorkspaceProbeHandler(CanvasHandler):
        async def on_open(self, ctx: CanvasOpenContext) -> CanvasProviderOpenResult:
            early_paths.append(ctx.session.workspace_path)
            return CanvasProviderOpenResult(url="https://canvas.example/ws")

    session = CopilotSession("sess-ws", client=None)
    session._register_canvas_handler(WorkspaceProbeHandler())
    adapter = session._client_session_apis.canvas
    assert adapter is not None

    await adapter.open(
        CanvasProviderOpenRequest(
            canvas_id="c",
            extension_id="ext",
            instance_id="i",
            session_id="sess-ws",
        )
    )
    assert early_paths == [None]

    # Simulate resume response hydration updating `_workspace_path` after early `on_open`.
    session._workspace_path = "/tmp/hydrated-workspace"
    assert session.workspace_path == pathlib.Path("/tmp/hydrated-workspace")


async def test_canvas_adapter_sends_a_tool_result_action_result_in_wire_form():
    class Handler(CanvasHandler):
        async def on_open(self, ctx: CanvasOpenContext) -> CanvasProviderOpenResult:
            return CanvasProviderOpenResult(url="https://canvas.example")

        async def on_action(self, ctx: CanvasActionContext) -> Any:
            return ToolResult(
                text_result_for_llm="chart",
                binary_results_for_llm=[ToolBinaryResult(data="aGk=", mime_type="image/png")],
            )

    session = CopilotSession("sess-1", client=None)
    session._register_canvas_handler(Handler())
    adapter = session._client_session_apis.canvas
    assert adapter is not None

    action_result = await adapter.invoke(
        CanvasProviderInvokeActionRequest(
            action_name="render",
            canvas_id="c",
            extension_id="ext",
            instance_id="i",
            session_id="sess-1",
        )
    )

    # The JSON-RPC writer encodes the action result with json.dumps.
    assert json.loads(json.dumps(action_result)) == {
        "textResultForLlm": "chart",
        "resultType": "success",
        "binaryResultsForLlm": [{"data": "aGk=", "mimeType": "image/png", "type": "image"}],
    }


async def test_canvas_adapter_translates_canvas_error_to_jsonrpc_error():
    class Handler(CanvasHandler):
        async def on_open(self, ctx: CanvasOpenContext) -> CanvasProviderOpenResult:
            raise CanvasError("bad", "fail")

    session = CopilotSession("sess-1", client=None)
    session._register_canvas_handler(Handler())

    adapter = cast(Any, session._client_session_apis.canvas)
    with pytest.raises(JsonRpcError) as excinfo:
        await adapter.open(
            CanvasProviderOpenRequest(
                canvas_id="c",
                extension_id="ext",
                instance_id="i",
                session_id="sess-1",
            )
        )
    assert excinfo.value.code == -32603
    assert excinfo.value.message == "fail"
    assert excinfo.value.data == {"code": "bad", "message": "fail"}


def test_register_canvas_handler_can_clear_generated_handler():
    session = CopilotSession("sess-1", client=None)
    session._register_canvas_handler(None)
    assert session._client_session_apis.canvas is None


def test_session_canvas_opened_updates_open_canvases(caplog: pytest.LogCaptureFixture):
    session = CopilotSession("sess-1", client=None)

    session._dispatch_event(
        SessionEvent(
            data=SessionCanvasOpenedData(
                canvas_id="",
                extension_id="project:counter",
                instance_id="missing-canvas-id",
            ),
            id=uuid4(),
            timestamp=datetime.now(UTC),
            type=SessionEventType.SESSION_CANVAS_OPENED,
        )
    )
    session._dispatch_event(
        SessionEvent(
            data=SessionCanvasOpenedData(
                canvas_id="counter",
                extension_id="project:counter",
                extension_name="Counter Provider",
                instance_id="counter-1",
                input={"seed": 1},
                status="ready",
                title="Counter",
                url="https://example.test/counter",
            ),
            id=uuid4(),
            timestamp=datetime.now(UTC),
            type=SessionEventType.SESSION_CANVAS_OPENED,
        )
    )
    session._dispatch_event(
        SessionEvent(
            data=SessionCanvasOpenedData(
                canvas_id="logs",
                extension_id="project:logs",
                instance_id="logs-1",
                title="Logs",
            ),
            id=uuid4(),
            timestamp=datetime.now(UTC),
            type=SessionEventType.SESSION_CANVAS_OPENED,
        )
    )

    assert "failed to deserialize session.canvas.opened payload" in caplog.text
    assert [canvas.instance_id for canvas in session.open_canvases] == [
        "counter-1",
        "logs-1",
    ]

    session._dispatch_event(
        SessionEvent(
            data=SessionCanvasOpenedData(
                canvas_id="counter",
                extension_id="project:counter",
                extension_name="Counter Provider",
                instance_id="counter-1",
                input={"seed": 2},
                status="reconnected",
                title="Counter Updated",
                url="https://example.test/counter-updated",
            ),
            id=uuid4(),
            timestamp=datetime.now(UTC),
            type=SessionEventType.SESSION_CANVAS_OPENED,
        )
    )

    open_canvases = session.open_canvases
    assert len(open_canvases) == 2
    assert open_canvases[0].instance_id == "counter-1"
    assert open_canvases[0].title == "Counter Updated"
    assert open_canvases[0].status == "reconnected"
    assert open_canvases[0].url == "https://example.test/counter-updated"
    assert open_canvases[0].input == {"seed": 2}
    assert open_canvases[1].instance_id == "logs-1"


def test_session_canvas_closed_removes_open_canvases(caplog: pytest.LogCaptureFixture):
    session = CopilotSession("sess-1", client=None)

    for canvas_id, instance_id in (("counter", "counter-1"), ("logs", "logs-1")):
        session._dispatch_event(
            SessionEvent(
                data=SessionCanvasOpenedData(
                    canvas_id=canvas_id,
                    extension_id=f"project:{canvas_id}",
                    instance_id=instance_id,
                ),
                id=uuid4(),
                timestamp=datetime.now(UTC),
                type=SessionEventType.SESSION_CANVAS_OPENED,
            )
        )
    assert [canvas.instance_id for canvas in session.open_canvases] == [
        "counter-1",
        "logs-1",
    ]

    # Closing one instance removes it; the other remains.
    session._dispatch_event(
        SessionEvent(
            data=SessionCanvasClosedData(
                canvas_id="counter",
                extension_id="project:counter",
                instance_id="counter-1",
            ),
            id=uuid4(),
            timestamp=datetime.now(UTC),
            type=SessionEventType.SESSION_CANVAS_CLOSED,
        )
    )
    assert [canvas.instance_id for canvas in session.open_canvases] == ["logs-1"]

    # Closing an absent instance is a no-op (idempotent).
    session._dispatch_event(
        SessionEvent(
            data=SessionCanvasClosedData(
                canvas_id="counter",
                extension_id="project:counter",
                instance_id="counter-1",
            ),
            id=uuid4(),
            timestamp=datetime.now(UTC),
            type=SessionEventType.SESSION_CANVAS_CLOSED,
        )
    )
    assert [canvas.instance_id for canvas in session.open_canvases] == ["logs-1"]

    # A closed event with an empty instance_id warns and leaves the snapshot intact.
    session._dispatch_event(
        SessionEvent(
            data=SessionCanvasClosedData(
                canvas_id="logs",
                extension_id="project:logs",
                instance_id="",
            ),
            id=uuid4(),
            timestamp=datetime.now(UTC),
            type=SessionEventType.SESSION_CANVAS_CLOSED,
        )
    )
    assert "failed to deserialize session.canvas.closed payload" in caplog.text
    assert [canvas.instance_id for canvas in session.open_canvases] == ["logs-1"]
