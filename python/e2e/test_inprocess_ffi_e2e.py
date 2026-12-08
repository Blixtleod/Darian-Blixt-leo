"""E2E smoke test for the in-process (FFI) transport.

Starts a client over the in-process FFI transport, performs a ``ping``
round-trip through the native runtime library, and stops cleanly. Covers both
the default with no environment override and explicit connection selection.

Mirrors nodejs/test/e2e/inprocess_ffi.e2e.test.ts.
"""

from __future__ import annotations

import asyncio
import os
import threading

import pytest

from copilot._generated.rpc import (
    HostTransportKind,
    HostTransportProtocol,
    HostTransportRequest,
    HostTransportStartRequest,
)
from copilot._jsonrpc import JsonRpcError
from copilot.client import CopilotClient, RuntimeConnection, _InternalTestOptions

from .testharness import E2ETestContext

pytestmark = pytest.mark.asyncio(loop_scope="module")


class TestInProcessFfi:
    async def test_cancelled_stop_can_restart_and_ping(
        self, ctx: E2ETestContext, tmp_path, monkeypatch: pytest.MonkeyPatch
    ):
        client = ctx.create_inprocess_client(
            mode="empty",
            runtime=RuntimeConnection.for_inprocess(base_directory=str(tmp_path / "host")),
            github={"use_logged_in_user": False},
        )
        loop = asyncio.get_running_loop()
        shutdown_started = asyncio.Event()
        disposed = asyncio.Event()
        release_shutdown = threading.Event()
        stopping = None
        try:
            await client.start()
            assert (await client.ping("before shutdown")).message == "pong: before shutdown"
            host = client._ffi_host
            rpc = client._client
            assert host is not None
            assert rpc is not None
            reader = rpc._read_thread
            assert reader is not None
            host_shutdown = host._lib.host_shutdown
            dispose = host.dispose

            def hold_native_shutdown(server_id: int) -> bool:
                # EOF has been delivered, but the original host still owns native resources.
                loop.call_soon_threadsafe(shutdown_started.set)
                release_shutdown.wait()
                return host_shutdown(server_id)

            def dispose_and_signal() -> None:
                try:
                    dispose()
                finally:
                    loop.call_soon_threadsafe(disposed.set)

            monkeypatch.setattr(host._lib, "host_shutdown", hold_native_shutdown)
            monkeypatch.setattr(host, "dispose", dispose_and_signal)
            stopping = asyncio.create_task(client.stop())
            await shutdown_started.wait()
            await asyncio.to_thread(reader.join)

            with pytest.raises(
                RuntimeError, match="Client disconnected during session initialization"
            ):
                await client.start()
            assert client._ffi_host is host
            stopping.cancel()
            with pytest.raises(asyncio.CancelledError):
                await stopping

            release_shutdown.set()
            await disposed.wait()
            assert host._server_id == 0
            assert host._connection_id == 0
            await client.start()
            assert (await client.ping("after cancelled shutdown")).message == (
                "pong: after cancelled shutdown"
            )
        finally:
            release_shutdown.set()
            if stopping is not None:
                await asyncio.gather(stopping, return_exceptions=True)
                if shutdown_started.is_set():
                    await disposed.wait()
            await client.force_stop()

    @pytest.mark.parametrize("retirement", ["unsubscribe", "connection"])
    async def test_original_inprocess_connection_can_host_transport(
        self, ctx, tmp_path, retirement
    ):
        client = ctx.create_inprocess_client(
            mode="coding-agent",
            runtime=RuntimeConnection.for_inprocess(base_directory=str(tmp_path / "host")),
        )
        await client.start()
        connection = client._client
        method = "runtimeHost.extensionHostStateChanged"
        notification_handler = connection.notification_method_handlers[method]
        deliveries = asyncio.Queue()
        delivery_tasks = []
        release = asyncio.Event()
        first_started = asyncio.Event()
        observed = []
        retired_observed = []
        responses = []

        async def record_delivery(params):
            task = asyncio.current_task()
            delivery_tasks.append(task)
            deliveries.put_nowait((params["sessionId"], task))
            await notification_handler(params)

        connection.set_notification_method_handler(method, record_delivery)

        async def observer(session_id):
            observed.append(session_id)
            responses.append((await client.ping(session_id)).message)
            if len(observed) == 1:
                first_started.set()
                await release.wait()

        async def retired_observer(session_id):
            retired_observed.append(session_id)

        unsubscribe = client.on_extension_host_state_changed(observer)
        unsubscribe_retired = client.on_extension_host_state_changed(retired_observer)
        try:
            await client.set_extension_host_state_notifications_enabled(True)
            session = await client.create_session(working_directory=ctx.work_dir)
            await first_started.wait()
            first_id, first_delivery = await deliveries.get()
            assert first_id == session.session_id
            second = await client.create_session(working_directory=ctx.work_dir)
            second_id, second_delivery = await deliveries.get()
            assert second_id == second.session_id
            assert not first_delivery.done()
            assert not second_delivery.done()
            assert observed == [session.session_id]
            assert responses == [f"pong: {session.session_id}"]
            await client.set_extension_host_state_notifications_enabled(False)
            await session.disconnect()
            await second.disconnect()
            listener = await client.rpc.host.transports.start(
                HostTransportStartRequest(
                    protocol=HostTransportProtocol.JSON_RPC, transport=HostTransportKind.TCP
                )
            )
            assert listener.transport_id
            assert listener.address
            try:
                host, port = listener.address.rsplit(":", 1)
                async with CopilotClient(
                    mode="coding-agent",
                    runtime=RuntimeConnection.for_tcp(host, int(port)),
                ) as peer:
                    with pytest.raises(JsonRpcError, match="SDK-owned runtime controller"):
                        await peer.set_extension_host_state_notifications_enabled(True)
            finally:
                await client.rpc.host.transports.stop(
                    HostTransportRequest(transport_id=listener.transport_id)
                )
            assert (await client.ping("host remains available")).message == (
                "pong: host remains available"
            )
            if retirement == "unsubscribe":
                unsubscribe_retired()
            else:
                await client.force_stop()
                assert connection.is_closed
            release.set()
            await asyncio.gather(first_delivery, second_delivery)
            expected = (
                [session.session_id, second.session_id]
                if retirement == "unsubscribe"
                else [session.session_id]
            )
            assert observed == expected
            assert responses == [f"pong: {session_id}" for session_id in expected]
            assert retired_observed == []
        finally:
            release.set()
            unsubscribe()
            unsubscribe_retired()
            for task in delivery_tasks:
                if not task.done():
                    task.cancel()
            await asyncio.gather(*delivery_tasks, return_exceptions=True)
            await client.force_stop()

    async def test_independent_hosts_overlap_and_survive_sibling_shutdown(self, ctx, tmp_path):
        original_environment = os.environ.copy()
        original_cwd = os.getcwd()
        for side in ("first", "second"):
            await ctx.set_copilot_user_by_token(
                f"ffi-{side}-token",
                {
                    "login": side,
                    "copilot_plan": "individual_pro",
                    "endpoints": {"api": ctx.proxy_url, "telemetry": ctx.proxy_url},
                },
            )
        clients = [
            ctx.create_inprocess_client(
                mode="coding-agent",
                _test_options=_InternalTestOptions(
                    copilot_api_url=ctx.proxy_url, github_api_url=ctx.proxy_url
                ),
                runtime=RuntimeConnection.for_inprocess(base_directory=str(tmp_path / side)),
                github={"token": f"ffi-{side}-token", "use_logged_in_user": False},
            )
            for side in ("first", "second")
        ]
        try:
            await asyncio.gather(*(client.start() for client in clients))
            statuses = await asyncio.gather(*(client.get_auth_status() for client in clients))
            assert all(status.is_authenticated for status in statuses)
            sessions = await asyncio.gather(
                *(client.create_session(working_directory=ctx.work_dir) for client in clients)
            )
            identities = await asyncio.gather(
                *(session.rpc.git_hub_auth.get_status() for session in sessions)
            )
            assert [identity.login for identity in identities] == ["first", "second"]
            for side, session in zip(("first", "second"), sessions, strict=True):
                assert session.workspace_path == (
                    tmp_path / side / "session-state" / session.session_id
                )
            replies = await asyncio.gather(
                *(client.ping(str(index)) for index, client in enumerate(clients))
            )
            assert [reply.message for reply in replies] == ["pong: 0", "pong: 1"]
            await clients[0].stop()
            assert (await clients[1].ping("survivor")).message == "pong: survivor"
            assert (await sessions[1].rpc.git_hub_auth.get_status()).login == "second"
            assert os.environ == original_environment
            assert os.getcwd() == original_cwd
        finally:
            await asyncio.gather(*(client.force_stop() for client in clients))

    async def test_should_start_and_connect_over_in_process_ffi_by_default(
        self, ctx: E2ETestContext, monkeypatch
    ):
        # In-process hosting loads runtime.node directly. ``ping`` is a purely local
        # RPC round-trip, so no auth or replay proxy is involved. Explicit
        # for_inprocess selection plus stop/force_stop are covered above.
        with monkeypatch.context() as environment:
            environment.delenv("COPILOT_SDK_DEFAULT_CONNECTION", raising=False)
            client = CopilotClient(mode="coding-agent")
        await client.start()

        try:
            assert client._ffi_host is not None
            pong = await client.ping("ffi message")
            assert pong.message == "pong: ffi message"
            assert pong.timestamp is not None
        finally:
            await client.stop()
