# --------------------------------------------------------------------------------------------
#  Copyright (c) Microsoft Corporation. All rights reserved.
# --------------------------------------------------------------------------------------------

"""E2E tests asserting the runtime threads its session id into the
CopilotRequestHandler for both CAPI and BYOK sessions.

Mirrors ``nodejs/test/e2e/copilot_request_session_id.e2e.test.ts``. The handler
alone services every model-layer request (no upstream server, no CAPI proxy
acting as the inference endpoint), so the only source of ``ctx.session_id`` is
the runtime's own per-client threading.
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from pathlib import Path

import httpx
import pytest

from copilot import CopilotRequestContext, CopilotRequestHandler, TelemetryConfig
from copilot.session import PermissionHandler
from e2e.testharness.provider_options import byok_inference

from ._copilot_request_helpers import (
    assistant_text,
    build_inference_response,
    build_isolated_client,
    build_non_inference_response,
    is_inference_url,
    isolated_client_fixture,
)
from .testharness import E2ETestContext

pytestmark = pytest.mark.asyncio(loop_scope="module")


@dataclass
class _InterceptedRequest:
    url: str
    session_id: str | None
    agent_id: str | None
    parent_agent_id: str | None
    interaction_type: str | None
    traceparent: str | None
    tracestate: str | None


class _SessionIdHandler(CopilotRequestHandler):
    def __init__(self) -> None:
        self.records: list[_InterceptedRequest] = []

    async def send_request(
        self, request: httpx.Request, ctx: CopilotRequestContext
    ) -> httpx.Response:
        url = str(request.url)
        self.records.append(
            _InterceptedRequest(
                url=url,
                session_id=ctx.session_id,
                agent_id=ctx.agent_id,
                parent_agent_id=ctx.parent_agent_id,
                interaction_type=ctx.interaction_type,
                traceparent=ctx.traceparent,
                tracestate=ctx.tracestate,
            )
        )
        if is_inference_url(url):
            return build_inference_response(request)
        # Force /responses transport so the inference URL is predictable.
        return build_non_inference_response(url, supported_endpoints=["/responses"])


session_id_client = isolated_client_fixture(_SessionIdHandler)


def _assert_agent_metadata(record: _InterceptedRequest) -> None:
    assert record.agent_id
    assert record.interaction_type


class TestCopilotRequestSessionId:
    capi_session_id: str | None = None

    async def test_threads_session_id_into_capi_session(self, session_id_client):
        client, handler = session_id_client
        await client.start()
        baseline = len(handler.records)
        session = await client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )
        TestCopilotRequestSessionId.capi_session_id = session.session_id
        text = ""
        try:
            result = await session.send_and_wait("Say OK.", timeout=float("inf"))
            text = assistant_text(result)
        finally:
            await session.disconnect()

        inference = [r for r in handler.records[baseline:] if is_inference_url(r.url)]
        assert len(inference) > 0, "expected at least one intercepted inference request"
        for r in inference:
            assert r.session_id == session.session_id, (
                "CAPI inference request must carry the runtime session id"
            )
            _assert_agent_metadata(r)

        # Validate the final assistant response arrived (guards against truncated captures)
        assert "OK from the synthetic" in text

    async def test_threads_session_id_into_byok_session(self, session_id_client):
        client, handler = session_id_client
        await client.start()
        baseline = len(handler.records)
        session = await client.create_session(
            model="claude-sonnet-5",
            permissions={"on_request": PermissionHandler.approve_all},
            inference={
                **byok_inference(
                    {
                        "type": "openai",
                        "wire_api": "responses",
                        "base_url": "https://byok.invalid/v1",
                        "api_key": "byok-secret",
                        "model_id": "claude-sonnet-5",
                        "wire_model": "claude-sonnet-5",
                    },
                    "claude-sonnet-5",
                )
            },
            github={"capi": {"enabled": False}},
        )
        byok_session_id = session.session_id
        text = ""
        try:
            result = await session.send_and_wait("Say OK.", timeout=float("inf"))
            text = assistant_text(result)
        finally:
            await session.disconnect()

        inference = [r for r in handler.records[baseline:] if is_inference_url(r.url)]
        assert len(inference) > 0, "expected at least one intercepted BYOK inference request"
        for r in inference:
            assert r.session_id == byok_session_id, (
                "BYOK inference request must carry the runtime session id"
            )
            _assert_agent_metadata(r)

        # Session ids are per-session, so the two turns must differ.
        assert byok_session_id != TestCopilotRequestSessionId.capi_session_id

        # Validate the final assistant response arrived (guards against truncated captures)
        assert "OK from the synthetic" in text


class TestCopilotRequestTraceContext:
    async def test_reports_chat_span_traceparent_to_handler(self, ctx: E2ETestContext):
        telemetry_path = Path(ctx.work_dir) / "request-handler-trace.jsonl"
        handler = _SessionIdHandler()
        client = build_isolated_client(
            ctx,
            handler,
            observability={
                "telemetry": TelemetryConfig(
                    file_path=str(telemetry_path),
                    exporter_type="file",
                    source_name="python-request-handler-trace-e2e",
                )
            },
        )
        try:
            session = await client.create_session(
                permissions={"on_request": PermissionHandler.approve_all}
            )
            try:
                text = assistant_text(await session.send_and_wait("Say OK.", timeout=float("inf")))
            finally:
                await session.disconnect()
            assert "OK from the synthetic" in text
        finally:
            # Stopping the client flushes the file exporter.
            await client.stop()

        chat_spans = [
            entry
            for entry in (
                json.loads(line)
                for line in telemetry_path.read_text(encoding="utf-8").splitlines()
                if line.strip()
            )
            if entry.get("type") == "span"
            and (entry.get("attributes") or {}).get("gen_ai.operation.name") == "chat"
        ]

        inference = [r for r in handler.records if is_inference_url(r.url)]
        assert len(inference) > 0, "expected at least one intercepted inference request"
        for r in inference:
            match = re.fullmatch(
                r"00-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}", r.traceparent or ""
            )
            assert match, f"unexpected traceparent {r.traceparent!r}"
            assert any(
                span.get("traceId") == match.group(1) and span.get("spanId") == match.group(2)
                for span in chat_spans
            ), f"no exported chat span matches traceparent {r.traceparent!r}"
