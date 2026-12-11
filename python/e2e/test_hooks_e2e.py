"""
Tests for session hooks functionality
"""

import os

import httpx
import pytest

from copilot import CopilotClient, RuntimeConnection, SessionLifecycleMode
from copilot.session import PermissionHandler

from .testharness import E2ETestContext
from .testharness.context import DEFAULT_GITHUB_TOKEN, SNAPSHOTS_DIR
from .testharness.helper import write_file

pytestmark = pytest.mark.asyncio(loop_scope="module")


class TestHooks:
    @pytest.mark.parametrize(
        "mode", [SessionLifecycleMode.PER_TURN, SessionLifecycleMode.INTERACTIVE]
    )
    async def test_lifecycle_mode_enum_on_create_and_resume(
        self, ctx: E2ETestContext, mode: SessionLifecycleMode
    ):
        timeline = []

        async def on_session_start(input_data, invocation):
            timeline.append(("start", input_data["source"], invocation["session_id"]))

        async def on_session_end(_input_data, invocation):
            timeline.append(("end", invocation["session_id"]))

        def client():
            return CopilotClient(
                mode="coding-agent",
                runtime=RuntimeConnection.for_spawned_stdio(
                    path=ctx.cli_path,
                    working_directory=ctx.work_dir,
                    base_directory=ctx.home_dir,
                    env=ctx.get_env(),
                ),
                github={"token": DEFAULT_GITHUB_TOKEN},
            )

        hooks = {
            "handlers": {
                "on_session_start": on_session_start,
                "on_session_end": on_session_end,
            }
        }
        async with httpx.AsyncClient(timeout=None) as proxy:
            response = await proxy.post(
                f"{ctx.proxy_url}/config",
                json={
                    "filePath": str(
                        SNAPSHOTS_DIR / "hooks_extended" / "should_invoke_sessionend_hook.yaml"
                    ),
                    "workDir": ctx.work_dir,
                    "replayOnly": True,
                },
            )
            response.raise_for_status()

            owner = client()
            try:
                session = await owner.create_session(
                    name="Python lifecycle mode",
                    permissions={"on_request": PermissionHandler.approve_all},
                    session_lifecycle_mode=mode,
                    hooks=hooks,
                )
                session_id = session.session_id
                assert timeline == []
                assert await session.send_and_wait("Say bye", timeout=float("inf")) is not None
                expected = [("start", "new", session_id)]
                if mode == SessionLifecycleMode.PER_TURN:
                    expected.append(("end", session_id))
                assert timeline == expected
            finally:
                await owner.stop()
            assert timeline == [("start", "new", session_id), ("end", session_id)]

            response = await proxy.post(
                f"{ctx.proxy_url}/scripted-responses",
                json=[
                    {
                        "requestIncludes": "PYTHON_LIFECYCLE_RESUME",
                        "requestInput": "user",
                        "content": "PYTHON_LIFECYCLE_RESUME_DONE",
                    }
                ],
            )
            response.raise_for_status()
            timeline.clear()
            owner = client()
            try:
                resumed = await owner.resume_session(
                    session_id,
                    permissions={"on_request": PermissionHandler.approve_all},
                    session_lifecycle_mode=mode,
                    hooks=hooks,
                )
                assert timeline == []
                answer = await resumed.send_and_wait(
                    "PYTHON_LIFECYCLE_RESUME", timeout=float("inf")
                )
                assert answer is not None
                assert answer.data.content == "PYTHON_LIFECYCLE_RESUME_DONE"
                expected = [("start", "resume", session_id)]
                if mode == SessionLifecycleMode.PER_TURN:
                    expected.append(("end", session_id))
                assert timeline == expected
            finally:
                await owner.stop()
            assert timeline == [("start", "resume", session_id), ("end", session_id)]

    async def test_should_invoke_both_pretooluse_and_posttooluse_hooks_for_a_single_tool_call(
        self, ctx: E2ETestContext
    ):
        """Test that both preToolUse and postToolUse hooks fire for the same tool call"""
        pre_tool_use_inputs = []
        post_tool_use_inputs = []
        invocation_session_ids = []

        async def on_pre_tool_use(input_data, invocation):
            pre_tool_use_inputs.append(input_data)
            invocation_session_ids.append(invocation["session_id"])
            return {"permissionDecision": "allow"}

        async def on_post_tool_use(input_data, invocation):
            post_tool_use_inputs.append(input_data)
            invocation_session_ids.append(invocation["session_id"])
            return None

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all},
            hooks={
                "handlers": {
                    "on_pre_tool_use": on_pre_tool_use,
                    "on_post_tool_use": on_post_tool_use,
                }
            },
        )

        write_file(ctx.work_dir, "both.txt", "Testing both hooks!")

        await session.send_and_wait("Read the contents of both.txt", timeout=float("inf"))

        # Both hooks should have been called
        assert len(pre_tool_use_inputs) > 0
        assert len(post_tool_use_inputs) > 0
        assert all(session_id == session.session_id for session_id in invocation_session_ids)
        assert any(inp.get("toolResult") is not None for inp in post_tool_use_inputs)

        # The same tool should appear in both
        pre_tool_names = [inp.get("toolName") for inp in pre_tool_use_inputs]
        post_tool_names = [inp.get("toolName") for inp in post_tool_use_inputs]
        common_tool = next((name for name in pre_tool_names if name in post_tool_names), None)
        assert common_tool

        await session.disconnect()

    async def test_should_deny_tool_execution_when_pretooluse_returns_deny(
        self, ctx: E2ETestContext
    ):
        """Test that returning deny in preToolUse prevents tool execution"""
        pre_tool_use_inputs = []

        async def on_pre_tool_use(input_data, invocation):
            pre_tool_use_inputs.append(input_data)
            # Deny all tool calls
            return {"permissionDecision": "deny"}

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all},
            hooks={"handlers": {"on_pre_tool_use": on_pre_tool_use}},
        )

        # Create a file
        original_content = "Original content that should not be modified"
        write_file(ctx.work_dir, "protected.txt", original_content)

        response = await session.send_and_wait(
            "Edit protected.txt and replace 'Original' with 'Modified'", timeout=float("inf")
        )

        # The hook should have been called
        assert len(pre_tool_use_inputs) > 0

        # The response should indicate the tool was denied (behavior may vary)
        # At minimum, we verify the hook was invoked
        assert response is not None

        # Strengthen: verify the actual deny behavior — the protected file was NOT
        # modified by the runtime even though the LLM tried to edit it. The
        # pre-tool-use hook denial blocks tool execution before it can mutate state.
        with open(os.path.join(ctx.work_dir, "protected.txt")) as f:
            actual_content = f.read()
        assert actual_content == original_content, (
            f"protected.txt should be unchanged after deny; got: {actual_content!r}"
        )

        await session.disconnect()
