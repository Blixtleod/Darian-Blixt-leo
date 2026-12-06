"""Chat with Copilot, or pass --observe-extensions for an offline observer example.

Set COPILOT_HOME to a private state directory for --observe-extensions.
"""

import asyncio
import os
import sys

from copilot import CopilotClient, RuntimeConnection
from copilot.session import PermissionHandler
from copilot.session_events import (
    AssistantMessageData,
    AssistantReasoningData,
    ToolExecutionStartData,
)

BLUE = "\033[34m"
RESET = "\033[0m"


async def observe_extensions():
    client = CopilotClient(
        mode="coding-agent",
        runtime=RuntimeConnection.for_inprocess(base_directory=os.environ["COPILOT_HOME"]),
        github={"token": "", "use_logged_in_user": False},
    )
    changes = asyncio.Queue()
    unsubscribe = client.on_extension_host_state_changed(changes.put_nowait)
    try:
        await client.set_extension_host_state_notifications_enabled(True)
        session = await client.create_session(
            enable_config_discovery=False,
            extensions={"enabled": False},
            permissions={"on_request": PermissionHandler.approve_all},
        )
        try:
            session_id = await changes.get()
            assert session_id == session.session_id
            print(f"The SDK observed the runtime extension state for {session_id}.")
            await client.set_extension_host_state_notifications_enabled(False)
        finally:
            await session.disconnect()
    finally:
        unsubscribe()
        await client.stop()


async def main():
    if sys.argv[1:] == ["--observe-extensions"]:
        await observe_extensions()
        return
    client = CopilotClient(mode="coding-agent")
    await client.start()
    session = await client.create_session(permissions={"on_request": PermissionHandler.approve_all})

    def on_event(event):
        output = None
        match event.data:
            case AssistantReasoningData() as data:
                output = f"[reasoning: {data.content}]"
            case ToolExecutionStartData() as data:
                output = f"[tool: {data.tool_name}]"
        if output:
            print(f"{BLUE}{output}{RESET}")

    session.on(on_event)

    print("Chat with Copilot (Ctrl+C to exit)\n")

    while True:
        user_input = input("You: ").strip()
        if not user_input:
            continue
        print()

        reply = await session.send_and_wait(user_input)
        assistant_output = None
        if reply:
            match reply.data:
                case AssistantMessageData() as data:
                    assistant_output = data.content
        print(f"\nAssistant: {assistant_output}\n")


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        print("\nBye!")
