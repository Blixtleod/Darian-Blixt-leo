"""
Tests for MCP servers and custom agents functionality
"""

import asyncio
import time
from copy import deepcopy
from pathlib import Path
from typing import cast

import pytest

from copilot._generated.rpc import _AgentsParseMarkdownRequest, _InternalServerRpc
from copilot.session import (
    CustomAgentConfig,
    MCPServerConfig,
    PermissionHandler,
    _MCPRawServerConfig,
)
from copilot.session_events import AgentModelPolicy, McpServerStatus

from .testharness import E2ETestContext

TEST_MCP_SERVER = str(
    (Path(__file__).parents[2] / "test" / "harness" / "test-mcp-server.mjs").resolve()
)
TEST_HARNESS_DIR = str((Path(__file__).parents[2] / "test" / "harness").resolve())

pytestmark = pytest.mark.asyncio(loop_scope="module")


def _test_mcp_servers(*server_names: str) -> dict[str, MCPServerConfig]:
    return {
        server_name: {
            "command": "node",
            "args": [TEST_MCP_SERVER],
            "tools": ["*"],
            "working_directory": TEST_HARNESS_DIR,
        }
        for server_name in server_names
    }


async def _wait_for_mcp_server_status(
    session, server_name: str, expected_status: McpServerStatus = McpServerStatus.CONNECTED
) -> None:
    deadline = time.monotonic() + 60
    last_status = "<not listed>"

    while True:
        result = await session.rpc.mcp.list()
        server = next((s for s in result.servers if s.name == server_name), None)
        if server is not None and server.status == expected_status:
            return
        last_status = server.status if server is not None else "<not listed>"
        if time.monotonic() >= deadline:
            break
        await asyncio.sleep(0.2)

    raise AssertionError(
        f"{server_name} did not reach {expected_status.value}; last status was {last_status}"
    )


class TestMCPServers:
    async def test_should_accept_mcp_server_configuration_on_session_resume(
        self, ctx: E2ETestContext
    ):
        """Test that MCP server configuration is accepted on session resume"""
        session1 = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}
        )
        session_id = session1.session_id

        # Resume with MCP servers
        mcp_servers = _test_mcp_servers("test-server")

        session2 = await ctx.client.resume_session(
            session_id,
            permissions={"on_request": PermissionHandler.approve_all},
            mcp={"servers": mcp_servers},
        )

        assert session2.session_id == session_id
        await _wait_for_mcp_server_status(session2, "test-server")

        await session2.disconnect()

    async def test_should_pass_literal_env_values_to_mcp_server_subprocess(
        self, ctx: E2ETestContext
    ):
        """Test that env values are passed as literals to MCP server subprocess"""
        mcp_servers: dict[str, MCPServerConfig] = {
            "env-echo": {
                "command": "node",
                "args": [TEST_MCP_SERVER],
                "tools": ["*"],
                "env": {"TEST_SECRET": "hunter2"},
                "working_directory": TEST_HARNESS_DIR,
            }
        }

        session = await ctx.client.create_session(
            permissions={"on_request": PermissionHandler.approve_all}, mcp={"servers": mcp_servers}
        )

        assert session.session_id is not None
        await _wait_for_mcp_server_status(session, "env-echo")

        message = await session.send_and_wait(
            "Use the env-echo/get_env tool to read the TEST_SECRET "
            "environment variable. Reply with just the value, nothing else.",
            timeout=float("inf"),
        )
        assert message is not None
        assert "hunter2" in message.data.content

        await session.disconnect()


class TestCustomAgents:
    async def test_should_preserve_raw_parsed_mcp_on_create_and_distinct_resume(
        self, ctx: E2ETestContext
    ):
        await ctx.client.start()

        async def definition(label: str, revision: int) -> CustomAgentConfig:
            parsed = await _InternalServerRpc(ctx.client._client).agents._parse_markdown(
                _AgentsParseMarkdownRequest(
                    markdown="\n".join(
                        [
                            "---",
                            f"name: {label}-agent",
                            "description: Raw MCP fields",
                            "mcp-servers:",
                            "  remote:",
                            "    type: sse",
                            f"    url: https://example.test/{label}",
                            "    tools: ['*']",
                            f"    cwd: {label}-cwd",
                            f"    working_directory: {label}-working",
                            "    deferTools: never",
                            "    defer_tools: auto",
                            f"    future: {{nested: [{revision}, null, true]}}",
                            "---",
                            "Help.",
                        ]
                    )
                )
            )
            assert parsed.agent is not None, parsed
            assert parsed.agent.mcp_servers is not None
            return {
                "name": parsed.agent.name,
                "prompt": parsed.agent.prompt,
                "mcp_servers": {
                    "remote": cast(
                        MCPServerConfig, _MCPRawServerConfig(parsed.agent.mcp_servers["remote"])
                    )
                },
            }

        created_definition = await definition("created", 9007199254740993)
        resumed_definition = await definition("resumed", 9007199254740995)
        before = deepcopy([created_definition, resumed_definition])
        created = await ctx.client.create_session(
            enable_config_discovery=False,
            agents={"definitions": [created_definition]},
            permissions={"on_request": PermissionHandler.approve_all},
        )
        created_agents = await created.rpc.agent.list()
        created_agent = next(
            agent for agent in created_agents.agents if agent.name == created_definition["name"]
        )
        assert created_agent.mcp_servers == created_definition["mcp_servers"]
        resumed = await ctx.client.resume_session(
            created.session_id,
            enable_config_discovery=False,
            agents={"definitions": [resumed_definition]},
            permissions={"on_request": PermissionHandler.approve_all},
        )
        resumed_agents = await resumed.rpc.agent.list()
        resumed_agent = next(
            agent for agent in resumed_agents.agents if agent.name == resumed_definition["name"]
        )
        assert resumed_agent.mcp_servers == resumed_definition["mcp_servers"]
        assert [created_definition, resumed_definition] == before
        await resumed.disconnect()

    async def test_should_accept_parsed_model_policy_on_create_and_resume(
        self, ctx: E2ETestContext
    ):
        await ctx.client.start()
        parsed = await _InternalServerRpc(ctx.client._client).agents._parse_markdown(
            _AgentsParseMarkdownRequest(
                markdown=(
                    "---\nname: policy-agent\ndescription: Tests policy conversion\n"
                    "model: claude-sonnet-5\n"
                    "model-policy: required\n---\nHelp with the task."
                )
            )
        )
        assert parsed.agent is not None
        assert parsed.agent.model == "claude-sonnet-5"
        assert parsed.agent.model_policy == AgentModelPolicy.REQUIRED
        definition: CustomAgentConfig = {
            "name": parsed.agent.name,
            "prompt": parsed.agent.prompt,
            "model": parsed.agent.model,
            "model_policy": parsed.agent.model_policy.value,
        }
        before = deepcopy(definition)
        created = await ctx.client.create_session(
            enable_config_discovery=False,
            agents={"definitions": [definition]},
            permissions={"on_request": PermissionHandler.approve_all},
        )
        created_agents = await created.rpc.agent.list()
        created_agent = next(
            agent for agent in created_agents.agents if agent.name == definition["name"]
        )
        assert created_agent.model_policy == AgentModelPolicy.REQUIRED
        session_id = created.session_id

        resumed = await ctx.client.resume_session(
            session_id,
            enable_config_discovery=False,
            agents={"definitions": [definition]},
            permissions={"on_request": PermissionHandler.approve_all},
        )
        resumed_agents = await resumed.rpc.agent.list()
        resumed_agent = next(
            agent for agent in resumed_agents.agents if agent.name == definition["name"]
        )
        assert resumed_agent.model_policy == AgentModelPolicy.REQUIRED
        assert definition == before
        await resumed.disconnect()
