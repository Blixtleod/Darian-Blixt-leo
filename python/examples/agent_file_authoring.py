"""Repository-only example of internal agent parsing on create and resume."""

import argparse
import asyncio
import os
from copy import deepcopy
from pathlib import Path
from typing import cast

from copilot import CopilotClient, PermissionHandler, RuntimeConnection
from copilot._generated.rpc import _AgentsParseMarkdownRequest, _InternalServerRpc
from copilot.session import CustomAgentConfig, MCPServerConfig, _MCPRawServerConfig


async def main(runtime: str, state_dir: str) -> None:
    directory = str(Path(state_dir).resolve())
    if os.path.dirname(runtime):
        runtime = str(Path(runtime).absolute())
    async with CopilotClient(
        mode="coding-agent",
        runtime=RuntimeConnection.for_spawned_stdio(
            path=runtime, base_directory=directory, working_directory=directory
        ),
        github={"use_logged_in_user": False},
    ) as client:
        markdown = (
            "---\nname: policy-agent\ndescription: Tests policy and raw MCP conversion\n"
            "model: claude-sonnet-5\nmodel-policy: required\n"
            "mcp-servers:\n  remote:\n    type: sse\n"
            "    url: https://example.test/created\n    tools: ['*']\n"
            "    cwd: created-cwd\n    working_directory: created-working\n"
            "    deferTools: never\n    defer_tools: auto\n"
            "    future: {nested: [9007199254740993, null, true]}\n"
            "---\nHelp with the task."
        )

        async def parse_agent(content: str) -> CustomAgentConfig:
            parsed = await _InternalServerRpc(client._client).agents._parse_markdown(
                _AgentsParseMarkdownRequest(markdown=content)
            )
            if parsed.agent is None or parsed.agent.mcp_servers is None:
                raise RuntimeError(parsed.message)
            definition: CustomAgentConfig = {
                "name": parsed.agent.name,
                "prompt": parsed.agent.prompt,
                "mcp_servers": {
                    "remote": cast(
                        MCPServerConfig, _MCPRawServerConfig(parsed.agent.mcp_servers["remote"])
                    )
                },
            }
            if parsed.agent.model is not None:
                definition["model"] = parsed.agent.model
            if parsed.agent.model_policy is not None:
                definition["model_policy"] = parsed.agent.model_policy.value
            return definition

        definition = await parse_agent(markdown)
        resumed_definition = await parse_agent(
            markdown.replace("policy-agent", "resumed-policy-agent")
            .replace("created", "resumed")
            .replace("9007199254740993", "9007199254740995")
        )
        before = deepcopy([definition, resumed_definition])
        created = await client.create_session(
            enable_config_discovery=False,
            agents={"definitions": [definition]},
            permissions={"on_request": PermissionHandler.approve_all},
        )
        created_agents = await created.rpc.agent.list()
        created_agent = next(
            agent for agent in created_agents.agents if agent.name == definition["name"]
        )
        assert created_agent.mcp_servers == definition["mcp_servers"]
        print("Created:", created_agents.to_dict())
        session_id = created.session_id
        resumed = await client.resume_session(
            session_id,
            enable_config_discovery=False,
            agents={"definitions": [resumed_definition]},
            permissions={"on_request": PermissionHandler.approve_all},
        )
        resumed_agents = await resumed.rpc.agent.list()
        resumed_agent = next(
            agent for agent in resumed_agents.agents if agent.name == resumed_definition["name"]
        )
        assert resumed_agent.mcp_servers == resumed_definition["mcp_servers"]
        assert [definition, resumed_definition] == before
        print("Resumed:", resumed_agents.to_dict())
        print("Caller configuration unchanged:", True)
        await resumed.disconnect()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", required=True, help="Path to the Copilot runtime")
    parser.add_argument("--state-dir", required=True, help="Directory for this example's state")
    args = parser.parse_args()
    Path(args.state_dir).mkdir(parents=True, exist_ok=True)
    asyncio.run(main(args.runtime, args.state_dir))
