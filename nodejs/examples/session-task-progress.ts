/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

// Set COPILOT_HOME to a private directory before this example starts.
import { CopilotClient, RuntimeConnection } from "../src/index.js";

const baseDirectory = process.env.COPILOT_HOME;
if (!baseDirectory) throw new Error("Set COPILOT_HOME to a private state directory");

await using client = new CopilotClient({
    mode: "coding-agent",
    runtime: RuntimeConnection.forInProcess({ baseDirectory }),
    github: { token: "", useLoggedInUser: false },
});
await using session = await client.createSession({
    enableConfigDiscovery: false,
    extensions: { enabled: false },
});
const { tasks } = await session.rpc.tasks.list();
console.log(`The runtime tracks ${tasks.length} background tasks.`);
for (const task of tasks) {
    const { progress } = await session.rpc.tasks.getProgress({ id: task.id });
    console.log(JSON.stringify({ id: task.id, progress }));
}
const { progress } = await session.rpc.tasks.getProgress({ id: "unknown-task" });
if (progress !== null) throw new Error("The runtime returned progress for an unknown task");
console.log("An unknown task has no progress.");
