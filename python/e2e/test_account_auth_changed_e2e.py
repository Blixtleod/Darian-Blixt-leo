"""E2E tests for account auth change notifications."""

import asyncio
import json
import uuid

import pytest

from copilot._generated.rpc import AccountLoginRequest, _AccountAuthChangedNotification
from copilot.client import CopilotClient, RuntimeConnection

from .testharness import E2ETestContext

pytestmark = pytest.mark.asyncio(loop_scope="module")


async def test_should_notify_credential_free_auth_state_on_login_and_logout(
    ctx: E2ETestContext, tmp_path
):
    token = f"github_pat_python_auth_changed_{uuid.uuid4().hex}"
    login = f"python-auth-changed-{uuid.uuid4().hex}"
    await ctx.set_copilot_user_by_token(
        token,
        {
            "login": login,
            "copilot_plan": "individual_pro",
            "endpoints": {"api": ctx.proxy_url},
            "analytics_tracking_id": f"tracking-{login}",
        },
    )
    home = str(tmp_path)
    env = {
        **ctx.get_env(),
        "COPILOT_DEBUG_GITHUB_API_URL": ctx.proxy_url,
        "COPILOT_HOME": home,
        "GH_CONFIG_DIR": home,
        "XDG_CONFIG_HOME": home,
        "XDG_STATE_HOME": home,
        "COPILOT_SDK_AUTH_TOKEN": "",
        "GH_TOKEN": "",
        "GITHUB_TOKEN": "",
        "COPILOT_DISABLE_KEYTAR": "1",
    }
    client = CopilotClient(
        mode="coding-agent",
        runtime=RuntimeConnection.for_spawned_stdio(
            path=ctx.cli_path, working_directory=ctx.work_dir, env=env
        ),
        github={"use_logged_in_user": False},
    )
    events: asyncio.Queue[_AccountAuthChangedNotification] = asyncio.Queue()
    removed: list[_AccountAuthChangedNotification] = []
    client._on_auth_changed(events.put_nowait)
    unsubscribe = client._on_auth_changed(removed.append)
    unsubscribe()
    try:
        await client.start()
        assert (await client.rpc.account.get_current_auth()).auth_info is None
        # The signed-out first load is reported so consumers can finish startup.
        startup = await events.get()
        assert startup.auth_info is None
        assert startup.selection_id is None

        await client.rpc.account.login(AccountLoginRequest(host="https://github.com", token=token))
        signed_in = await events.get()
        assert signed_in.auth_info is not None
        assert signed_in.auth_info.login == login
        assert signed_in.selection_id

        await client.rpc.account.logout_current()
        signed_out = await events.get()
        assert signed_out.auth_info is None
        assert signed_out.selection_id is None

        assert events.empty()
        assert removed == []
        serialized = json.dumps([signed_in.to_dict(), signed_out.to_dict()])
        assert token not in serialized
    finally:
        await client.stop()
