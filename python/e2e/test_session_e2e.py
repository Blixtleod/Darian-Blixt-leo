"""E2E Session Tests"""

import os
import uuid
from datetime import datetime

import pytest

from copilot import CopilotClient, ModelSwitchConfirmationRequiredError, RuntimeConnection
from copilot.rpc import MetadataContextInfoRequest, SessionModelListRequest
from copilot.session import PermissionHandler
from copilot.session_events import SessionCompactionCompleteData, SessionModelChangeData
from copilot.tools import Tool

from .testharness import (
    E2ETestContext,
    get_next_event_of_type,
    wait_for_condition,
)

pytestmark = pytest.mark.asyncio(loop_scope="module")


class TestSessions:
    async def test_should_create_and_disconnect_sessions(self, ctx: E2ETestContext):
        session = await ctx.client.create_session(
            model="claude-sonnet-5", permissions={"on_request": PermissionHandler.approve_all}
        )
        assert session.session_id

        messages = await session.get_events()
        assert len(messages) > 0
        assert messages[0].type.value == "session.start"
        assert messages[0].data.session_id == session.session_id
        assert messages[0].data.selected_model == "claude-sonnet-5"

        raw_events = await session.get_raw_events()
        assert raw_events
        assert raw_events[0]["type"] == "session.start"
        assert "parentId" in raw_events[0]
        assert raw_events[0]["parentId"] is None

        await session.disconnect()

        with pytest.raises(Exception, match="Session not found"):
            await session.get_events()

    async def test_should_create_a_session_with_appended_systemMessage_config(
        self, ctx: E2ETestContext
    ):
        system_message_suffix = "End each response with the phrase 'Have a nice day!'"
        session = await ctx.client.create_session(
            system_message={"mode": "append", "content": system_message_suffix},
            permissions={"on_request": PermissionHandler.approve_all},
        )

        assistant_message = await session.send_and_wait("What is your full name?", timeout=10.0)
        assert assistant_message is not None
        assert "GitHub" in assistant_message.data.content
        assert "Have a nice day!" in assistant_message.data.content

        # Also validate the underlying traffic
        traffic = await ctx.get_exchanges()
        system_message = _get_system_message(traffic[0])
        assert "GitHub" in system_message
        assert system_message_suffix in system_message

    async def test_should_create_a_session_with_replaced_systemMessage_config(
        self, ctx: E2ETestContext
    ):
        test_system_message = "You are an assistant called Testy McTestface. Reply succinctly."
        session = await ctx.client.create_session(
            system_message={"mode": "replace", "content": test_system_message},
            permissions={"on_request": PermissionHandler.approve_all},
        )

        assistant_message = await session.send_and_wait("What is your full name?", timeout=10.0)
        assert assistant_message is not None
        assert "GitHub" not in assistant_message.data.content
        assert "Testy" in assistant_message.data.content

        # Also validate the underlying traffic
        traffic = await ctx.get_exchanges()
        system_message = _get_system_message(traffic[0])
        assert system_message == test_system_message  # Exact match

    async def test_should_create_a_session_with_customized_systemMessage_config(
        self, ctx: E2ETestContext
    ):
        custom_tone = "Respond in a warm, professional tone. Be thorough in explanations."
        appended_content = "Always mention quarterly earnings."
        session = await ctx.client.create_session(
            system_message={
                "mode": "customize",
                "sections": {
                    "tone": {"action": "replace", "content": custom_tone},
                    "code_change_rules": {"action": "remove"},
                },
                "content": appended_content,
            },
            permissions={"on_request": PermissionHandler.approve_all},
        )

        try:
            await session.send("Who are you?")

            # Validate the system message sent to the model
            traffic = await ctx.wait_for_exchanges()
            system_message = _get_system_message(traffic[0])
            assert custom_tone in system_message
            assert appended_content in system_message
            assert "<code_change_instructions>" not in system_message
        finally:
            await session.disconnect()

    async def test_should_create_a_session_with_availableTools(self, ctx: E2ETestContext):
        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all},
            tools={"available_tools": ["view", "edit"]},
        )

        try:
            await session.send("What is 1+1?")

            # It only tells the model about the specified tools and no others
            traffic = await ctx.wait_for_exchanges()
            tools = traffic[0]["request"]["tools"]
            tool_names = [t["function"]["name"] for t in tools]
            assert len(tool_names) == 2
            assert "view" in tool_names
            assert "edit" in tool_names
        finally:
            await session.disconnect()

    async def test_should_create_a_session_with_excludedTools(self, ctx: E2ETestContext):
        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all},
            tools={"excluded_tools": ["view"]},
        )

        try:
            await session.send("What is 1+1?")

            # It has other tools, but not the one we excluded
            traffic = await ctx.wait_for_exchanges()
            tools = traffic[0]["request"]["tools"]
            tool_names = [t["function"]["name"] for t in tools]
            assert "edit" in tool_names
            assert "grep" in tool_names
            assert "view" not in tool_names
        finally:
            await session.disconnect()

    async def test_should_create_a_session_with_defaultAgent_excludedTools(
        self, ctx: E2ETestContext
    ):
        secret_tool = Tool(
            name="secret_tool",
            description="A secret tool hidden from the default agent",
            handler=lambda args: "SECRET",
            parameters={
                "type": "object",
                "properties": {"input": {"type": "string"}},
            },
        )

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all},
            tools={"definitions": [secret_tool]},
            agents={"default": {"excluded_tools": ["secret_tool"]}},
        )

        try:
            await session.send("What is 1+1?")

            # The real assertion: verify the runtime excluded the tool from the CAPI request
            traffic = await ctx.wait_for_exchanges()
            tools = traffic[0]["request"]["tools"]
            tool_names = [t["function"]["name"] for t in tools]
            assert "secret_tool" not in tool_names
        finally:
            await session.disconnect()

    async def test_should_resume_a_session_using_the_same_client(self, ctx: E2ETestContext):
        session1 = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )
        session_id = session1.session_id
        answer = await session1.send_and_wait("What is 1+1?")
        assert answer is not None
        assert "2" in answer.data.content

        # Resume using the same client
        session2 = await ctx.client.resume_session(
            session_id, permissions={"on_request": PermissionHandler.approve_all}
        )
        assert session2.session_id == session_id
        # The completed turn's assistant message is durable; session.idle is not.
        messages = await session2.get_events()
        assert not any(message.type.value == "session.error" for message in messages)
        answers = [message for message in messages if message.type.value == "assistant.message"]
        assert answers
        assert "2" in answers[-1].data.content

        # Can continue the conversation statefully
        answer3 = await session2.send_and_wait("Now if you double that, what do you get?")
        assert answer3 is not None
        assert "4" in answer3.data.content

    async def test_should_resume_a_session_using_a_new_client(self, ctx: E2ETestContext):
        session_id = f"e2e-new-client-{uuid.uuid4()}"
        session1 = await ctx.client.create_session(
            session_id=session_id, permissions={"on_request": PermissionHandler.approve_all}
        )
        assert session1.session_id == session_id
        answer = await session1.send_and_wait("What is 1+1?")
        assert answer is not None
        assert "2" in answer.data.content

        # Resume using a new client
        github_token = (
            "fake-token-for-e2e-tests" if os.environ.get("GITHUB_ACTIONS") == "true" else None
        )
        new_client = CopilotClient(
            mode="coding-agent",
            runtime=RuntimeConnection.for_spawned_stdio(
                path=ctx.cli_path, working_directory=ctx.work_dir, env=ctx.get_env()
            ),
            github={"token": github_token},
        )

        try:
            session2 = await new_client.resume_session(
                session_id, permissions={"on_request": PermissionHandler.approve_all}
            )
            assert session2.session_id == session_id

            messages = await session2.get_events()
            message_types = [m.type.value for m in messages]
            assert "user.message" in message_types
            assert "session.resume" in message_types

            # Can continue the conversation statefully
            answer2 = await session2.send_and_wait("Now if you double that, what do you get?")
            assert answer2 is not None
            assert "4" in answer2.data.content
        finally:
            await new_client.force_stop()

    async def test_should_list_sessions(self, ctx: E2ETestContext):
        # Create a couple of sessions and send messages to persist them
        session1 = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )
        await session1.send_and_wait("Say hello")
        session2 = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )
        await session2.send_and_wait("Say goodbye")

        sessions = []

        async def sessions_are_persisted() -> bool:
            nonlocal sessions
            sessions = await ctx.client.list_sessions()
            ids = {s.session_id for s in sessions}
            return {session1.session_id, session2.session_id} <= ids

        await wait_for_condition(
            sessions_are_persisted,
            timeout=10.0,
            timeout_message="Timed out waiting for both sessions to be listed.",
        )

        # List sessions and verify they're included
        assert isinstance(sessions, list)

        session_ids = [s.session_id for s in sessions]
        assert session1.session_id in session_ids
        assert session2.session_id in session_ids

        # Verify session metadata structure
        for session_data in sessions:
            assert hasattr(session_data, "session_id")
            assert hasattr(session_data, "start_time")
            assert hasattr(session_data, "modified_time")
            assert hasattr(session_data, "is_remote")
            # summary is optional
            assert isinstance(session_data.session_id, str)
            assert isinstance(session_data.start_time, datetime)
            assert isinstance(session_data.modified_time, datetime)
            assert isinstance(session_data.is_remote, bool)

        # Verify context field is present
        for session_data in sessions:
            assert hasattr(session_data, "context")
            if session_data.context is not None:
                assert hasattr(session_data.context, "working_directory")
                assert isinstance(session_data.context.working_directory, str)

    async def test_should_delete_session(self, ctx: E2ETestContext):
        # Create a session and send a message to persist it
        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )
        await session.send_and_wait("Hello")
        session_id = session.session_id

        sessions = []

        async def session_is_persisted() -> bool:
            nonlocal sessions
            sessions = await ctx.client.list_sessions()
            return any(s.session_id == session_id for s in sessions)

        await wait_for_condition(
            session_is_persisted,
            timeout=10.0,
            timeout_message=f"Timed out waiting for session {session_id} to be listed.",
        )

        # Verify session exists in the list
        session_ids = [s.session_id for s in sessions]
        assert session_id in session_ids

        await ctx.client.delete_session(session_id)

        # Verify session no longer exists in the list
        sessions_after = await ctx.client.list_sessions()
        session_ids_after = [s.session_id for s in sessions_after]
        assert session_id not in session_ids_after

        # Verify we cannot resume the deleted session
        with pytest.raises(Exception):
            await ctx.client.resume_session(
                session_id, permissions={"on_request": PermissionHandler.approve_all}
            )

    async def test_should_get_session_metadata(self, ctx: E2ETestContext):
        # Create a session and send a message to persist it
        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )
        await session.send_and_wait("Say hello")

        metadata = None

        async def metadata_is_available() -> bool:
            nonlocal metadata
            metadata = await ctx.client.get_session_metadata(session.session_id)
            return metadata is not None

        await wait_for_condition(
            metadata_is_available,
            timeout=10.0,
            timeout_message="Timed out waiting for session metadata to persist.",
        )

        # Get metadata for the session we just created
        assert metadata is not None
        assert metadata.session_id == session.session_id
        assert isinstance(metadata.start_time, datetime)
        assert isinstance(metadata.modified_time, datetime)
        assert isinstance(metadata.is_remote, bool)

        # Verify context field is present
        if metadata.context is not None:
            assert hasattr(metadata.context, "working_directory")
            assert isinstance(metadata.context.working_directory, str)

        # Verify non-existent session returns None
        not_found = await ctx.client.get_session_metadata("non-existent-session-id")
        assert not_found is None

    async def test_should_get_last_session_id(self, ctx: E2ETestContext):
        # Create a session and send a message to persist it
        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )
        await session.send_and_wait("Say hello")

        last_session_id = None

        async def last_session_is_persisted() -> bool:
            nonlocal last_session_id
            last_session_id = await ctx.client.get_last_session_id()
            return last_session_id == session.session_id

        await wait_for_condition(
            last_session_is_persisted,
            timeout=10.0,
            timeout_message=f"Timed out waiting for last session ID {session.session_id}.",
        )

        assert last_session_id == session.session_id

        await session.disconnect()

    async def test_should_abort_a_session(self, ctx: E2ETestContext):
        import asyncio

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )

        # Set up event listeners BEFORE sending to avoid race conditions
        wait_for_tool_start = get_next_event_of_type(session, "tool.execution_start", timeout=60.0)
        wait_for_session_idle = get_next_event_of_type(session, "session.idle", timeout=None)

        try:
            # Send a message that will trigger a long-running shell command
            await session.send(
                "run the shell command 'sleep 100' (note this works on both bash and PowerShell)"
            )

            _ = await wait_for_tool_start

            # Abort the session while the tool is running
            await session.abort()

            # Wait for session to become idle after abort
            _ = await asyncio.wait_for(wait_for_session_idle, timeout=30.0)
        finally:
            wait_for_tool_start.cancel()
            wait_for_session_idle.cancel()
            await asyncio.gather(wait_for_tool_start, wait_for_session_idle, return_exceptions=True)

        # The session should still be alive and usable after abort
        messages = await session.get_events()
        assert len(messages) > 0

        # Verify an abort event exists in messages
        abort_events = [m for m in messages if m.type.value == "abort"]
        assert len(abort_events) > 0, "Expected an abort event in messages"

        # We should be able to send another message
        answer = await session.send_and_wait("What is 2+2?", timeout=60.0)
        assert answer is not None
        assert "4" in answer.data.content

    async def test_should_receive_session_events(self, ctx: E2ETestContext):
        import asyncio

        # Use on_event to capture events dispatched after session creation begins.
        # session.start is emitted during or shortly after the session.create RPC;
        # if the session weren't registered in the sessions map before the RPC,
        # the event would be dropped.
        early_events = []
        session_start_event = asyncio.Event()

        def capture_early(event):
            early_events.append(event)
            if event.type.value == "session.start":
                session_start_event.set()

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all},
            events={"on_event": capture_early},
        )

        try:
            await asyncio.wait_for(session_start_event.wait(), timeout=10)
        except TimeoutError:
            pytest.fail("Timed out waiting for session.start event")
        assert any(e.type.value == "session.start" for e in early_events)

        received_events = []
        idle_event = asyncio.Event()

        def on_event(event):
            received_events.append(event)
            if event.type.value == "session.idle":
                idle_event.set()

        session.on(on_event)

        # Send a message to trigger events
        await session.send("What is 100+200?")

        # Wait for session to become idle
        try:
            await asyncio.wait_for(idle_event.wait(), timeout=60)
        except TimeoutError:
            pytest.fail("Timed out waiting for session.idle")

        # Should have received multiple events
        assert len(received_events) > 0
        event_types = [e.type.value for e in received_events]
        assert "user.message" in event_types
        assert "assistant.message" in event_types
        assert "session.idle" in event_types

        # Idle was observed live, so inspect the messages captured for this turn.
        assert "session.error" not in event_types
        assistant_messages = [
            event for event in received_events if event.type.value == "assistant.message"
        ]
        assert assistant_messages
        assert "300" in assistant_messages[-1].data.content

    async def test_session_log_emits_events_at_all_levels(self, ctx: E2ETestContext):
        import asyncio

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )

        received_events = []
        notifications_received = asyncio.Event()

        def on_event(event):
            if event.type.value in ("session.info", "session.warning", "session.error"):
                received_events.append(event)
                if len(received_events) >= 4:
                    notifications_received.set()

        unsubscribe = session.on(on_event)
        try:
            await session.log("Info message")
            await session.log("Warning message", level="warning")
            await session.log("Error message", level="error")
            await session.log("Ephemeral message", ephemeral=True)
            await asyncio.wait_for(notifications_received.wait(), timeout=10)
        finally:
            unsubscribe()

        by_message = {e.data.message: e for e in received_events}

        assert by_message["Info message"].type.value == "session.info"
        assert by_message["Info message"].data.info_type == "notification"

        assert by_message["Warning message"].type.value == "session.warning"
        assert by_message["Warning message"].data.warning_type == "notification"

        assert by_message["Error message"].type.value == "session.error"
        assert by_message["Error message"].data.error_type == "notification"

        assert by_message["Ephemeral message"].type.value == "session.info"
        assert by_message["Ephemeral message"].data.info_type == "notification"

    async def test_should_set_model_with_reasoning_effort(self, ctx: E2ETestContext):
        """Test that setModel passes reasoningEffort and it appears in the model_change event."""
        import asyncio

        isolated_ctx = E2ETestContext()
        await isolated_ctx.setup()
        try:
            await isolated_ctx.configure_for_test(
                "session", "should_set_model_with_reasoningeffort"
            )
            session = await isolated_ctx.client.create_session(
                permissions={"on_request": PermissionHandler.approve_all}
            )

            model_change_event = asyncio.get_event_loop().create_future()

            def on_event(event):
                if model_change_event.done():
                    return

                match event.data:
                    case SessionModelChangeData() as data:
                        model_change_event.set_result(data)

            session.on(on_event)

            await session.set_model("gpt-5.4", reasoning_effort="high")

            data = await asyncio.wait_for(model_change_event, timeout=30)
            assert data.new_model == "gpt-5.4"
            assert data.reasoning_effort == "high"
            await session.disconnect()
        finally:
            await isolated_ctx.teardown()

    async def test_send_returns_immediately_while_events_stream_in_background(
        self, ctx: E2ETestContext
    ):
        """`send` returns before the session goes idle; events are streamed."""
        import asyncio

        tool_entered = asyncio.Event()
        release_tool = asyncio.Event()

        async def hold_tool(_input, _invocation):
            tool_entered.set()
            await release_tool.wait()

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all},
            hooks={"handlers": {"on_pre_tool_use": hold_tool}},
        )
        events = []

        def on_event(event):
            events.append(event)

        unsubscribe = session.on(on_event)
        idle_task = get_next_event_of_type(session, "session.idle", timeout=None)
        send_task = asyncio.create_task(session.send("Run 'sleep 2 && echo done'"))
        try:
            await asyncio.wait_for(tool_entered.wait(), timeout=30.0)
            await asyncio.wait_for(send_task, timeout=30.0)

            # send() should return before turn completes (no session.idle yet)
            assert not any(event.type.value == "session.idle" for event in events)
            release_tool.set()

            try:
                await asyncio.wait_for(idle_task, timeout=30.0)
            except TimeoutError as exc:
                raise AssertionError(
                    "session.idle did not arrive after releasing the tool; "
                    f"observed events: {[event.type.value for event in events]}"
                ) from exc
            messages = [event for event in events if event.type.value == "assistant.message"]
            assert messages
            assert "done" in messages[-1].data.content
            assert any(event.type.value == "session.idle" for event in events)
        finally:
            release_tool.set()
            send_task.cancel()
            idle_task.cancel()
            await asyncio.gather(send_task, idle_task, return_exceptions=True)
            unsubscribe()
            await session.disconnect()

    async def test_sendandwait_blocks_until_session_idle_and_returns_final_assistant_message(
        self, ctx: E2ETestContext
    ):
        """The synchronous root-idle listener finishes before `send_and_wait` returns."""
        import asyncio

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )
        events: list[str] = []
        ordering: list[str] = []
        waiter_pending: list[bool] = []
        listener_loops = []
        loop = asyncio.get_running_loop()

        def on_event(event):
            events.append(event.type.value)
            if event.type.value == "session.idle" and not event.agent_id:
                ordering.append("listener entered")
                listener_loops.append(asyncio.get_running_loop())
                waiter_pending.append(not send_task.done())
                # Dispatch is synchronous on the asyncio loop, even though the
                # JSON-RPC reader is a thread. A blocking gate would deadlock it.
                ordering.append("listener completed")

        unsubscribe = session.on(on_event)
        try:
            send_task = asyncio.create_task(session.send_and_wait("What is 2+2?"))
            response = await send_task
            ordering.append("wait returned")
            assert ordering == ["listener entered", "listener completed", "wait returned"]
            assert waiter_pending == [True]
            assert listener_loops == [loop]
            assert response is not None
            assert response.type.value == "assistant.message"
            assert "4" in (response.data.content or "")
            assert "session.idle" in events
            assert "assistant.message" in events
        finally:
            unsubscribe()
            await session.disconnect()

    async def test_sendandwait_throws_on_timeout(self, ctx: E2ETestContext):
        """`send_and_wait` raises TimeoutError when the session does not become idle."""
        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )

        try:
            with pytest.raises(TimeoutError) as exc_info:
                await session.send_and_wait(
                    "Run 'sleep 2 && echo done'",
                    timeout=0.1,
                )
            assert "Timeout" in str(exc_info.value) or "timed out" in str(exc_info.value).lower()
        finally:
            # The deadline can expire before admission, so no idle event is guaranteed.
            # Disconnect drains any admitted work before the next test starts.
            await session.disconnect()

    async def test_sendandwait_throws_operationcanceledexception_when_token_cancelled(
        self, ctx: E2ETestContext
    ):
        """`send_and_wait` raises CancelledError when the surrounding task is cancelled."""
        import asyncio

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )

        tool_start_task = get_next_event_of_type(session, "tool.execution_start", timeout=60.0)
        idle_task = get_next_event_of_type(session, "session.idle", timeout=None)

        send_task = asyncio.create_task(
            session.send_and_wait(
                "run the shell command 'sleep 10' (note this works on both bash and PowerShell)",
                timeout=120.0,
            )
        )

        try:
            # Wait for the tool to begin executing before cancelling.
            await tool_start_task

            send_task.cancel()
            with pytest.raises((asyncio.CancelledError, BaseException)):
                await send_task

            # Cancelling only cancels the client-side wait; abort and wait for idle.
            await session.abort()
            await asyncio.wait_for(idle_task, timeout=30.0)
        finally:
            tool_start_task.cancel()
            idle_task.cancel()
            send_task.cancel()
            await asyncio.gather(tool_start_task, idle_task, send_task, return_exceptions=True)
            await session.disconnect()

    # The snapshot gives gpt-5.4 a 1,000-token prompt limit, so switching to it
    # needs the conversation compacted first.
    async def test_should_report_a_model_switch_confirmation_and_apply_the_decision(
        self, ctx: E2ETestContext
    ):
        # Replay the hand-written fixture without rewriting it: a re-recording
        # would drop its modelCatalog limit.
        await ctx.configure_for_test(
            "session",
            "should_report_a_model_switch_confirmation_and_apply_the_decision",
            replay_only=True,
        )
        session = await ctx.client.create_session(
            model="claude-sonnet-5",
            permissions={"on_request": PermissionHandler.approve_all},
        )

        async def current_model() -> str | None:
            return (await session.rpc.model.get_current()).model_id

        async def recorded_compactions() -> list[SessionCompactionCompleteData]:
            return [
                event.data
                for event in await session.get_events()
                if isinstance(event.data, SessionCompactionCompleteData)
            ]

        answer = await session.send_and_wait("What is 1+1?")
        assert answer is not None
        assert "2" in answer.data.content
        # The switch preflight reads the target's limit from the session's model
        # list; refetch it and wait until the session sees this snapshot's limit.
        await session.rpc.model.list(SessionModelListRequest(skip_cache=True))

        async def sees_target_limit() -> bool:
            info = await session.rpc.metadata.context_info(
                MetadataContextInfoRequest(0, 0, selected_model="gpt-5.4")
            )
            return info.context_info is not None and info.context_info.prompt_token_limit == 1000

        await wait_for_condition(
            sees_target_limit,
            timeout=30,
            timeout_message="The session never saw the snapshot's gpt-5.4 prompt limit.",
        )

        with pytest.raises(ModelSwitchConfirmationRequiredError) as error:
            await session.set_model("gpt-5.4")
        result = error.value.result
        assert result.status == "confirmation_required"
        confirmation = result.confirmation
        assert confirmation is not None
        assert confirmation.target_model_display_name
        assert confirmation.target_limit > 0
        assert confirmation.current_tokens > confirmation.target_limit
        assert await current_model() == "claude-sonnet-5"

        cancelled = await session.switch_model("gpt-5.4", compaction_decision="cancel")
        assert cancelled.status == "cancelled"
        assert await current_model() == "claude-sonnet-5"
        assert await recorded_compactions() == []

        applied = await session.switch_model("gpt-5.4", compaction_decision="compact")
        assert applied.status == "applied"
        assert await current_model() == "gpt-5.4"

        async def has_compaction() -> bool:
            return len(await recorded_compactions()) > 0

        await wait_for_condition(
            has_compaction,
            timeout=30,
            timeout_message="The switch compaction never reached the session history.",
        )
        compactions = await recorded_compactions()
        assert len(compactions) == 1
        assert compactions[0].success
        assert compactions[0].summary_content is not None
        assert "MODEL_SWITCH_SUMMARY" in compactions[0].summary_content

        await session.disconnect()

    async def test_handler_exception_does_not_halt_event_delivery(self, ctx: E2ETestContext):
        """A throwing handler does not stop subsequent events from being delivered."""
        import asyncio

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )

        event_count = 0
        idle_event = asyncio.Event()

        def handler(event):
            nonlocal event_count
            event_count += 1
            if event_count == 1:
                raise RuntimeError("boom")
            if event.type.value == "session.idle":
                idle_event.set()

        session.on(handler)

        await session.send("What is 1+1?")

        try:
            await asyncio.wait_for(idle_event.wait(), timeout=30.0)
        except TimeoutError:
            pytest.fail("Timed out waiting for session.idle after handler exception")

        # Handler saw more than just the first (throwing) event.
        assert event_count > 1

        await session.disconnect()

    async def test_disposeasync_from_handler_does_not_deadlock(self, ctx: E2ETestContext):
        """Calling `disconnect` from inside a handler must not deadlock.

        Named to match the C# snapshot file `disposeasync_from_handler_does_not_deadlock.yaml`.
        """
        import asyncio

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )

        disposed = asyncio.Event()
        disconnect_started = False

        def handler(event):
            nonlocal disconnect_started
            # Disconnect once the assistant.message has arrived (CAPI has completed),
            # so we don't leak in-flight CAPI requests into a sibling test's snapshot.
            if event.type.value == "assistant.message" and not disconnect_started:
                disconnect_started = True

                async def _disconnect():
                    try:
                        await session.disconnect()
                    finally:
                        disposed.set()

                asyncio.get_event_loop().create_task(_disconnect())

        session.on(handler)

        await session.send("What is 1+1?")

        try:
            await asyncio.wait_for(disposed.wait(), timeout=10.0)
        except TimeoutError:
            pytest.fail("disconnect from within handler appears to have deadlocked")


def _get_system_message(exchange: dict) -> str:
    messages = exchange.get("request", {}).get("messages", [])
    for msg in messages:
        if msg.get("role") == "system":
            return msg.get("content", "")
    return ""
