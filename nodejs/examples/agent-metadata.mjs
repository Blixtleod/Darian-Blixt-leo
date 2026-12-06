/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

// Run with the matching checkout's runtime. The local provider needs no credentials.
import assert from "node:assert/strict";
import { once } from "node:events";
import { mkdtemp, rm } from "node:fs/promises";
import { createServer } from "node:http";
import { resolve } from "node:path";
import { CopilotClient, RuntimeConnection } from "../dist/index.js";

const runtimePath = process.argv[2];
if (!runtimePath) {
    throw new Error("Usage: node examples/agent-metadata.mjs <same-checkout copilot-runtime path>");
}

const agent = {
    name: "Boundary Reviewer",
    description: "Reviews public boundaries",
    instructions: "Check each public boundary.",
};
const model = "gpt-5.2";
const server = createServer(async (request, response) => {
    let body = "";
    for await (const chunk of request) body += chunk;
    if (body.includes("Cancel this metadata attempt")) {
        server.emit("metadata-held");
        return;
    }
    response.writeHead(200, { "content-type": "application/json" });
    response.end(
        JSON.stringify({
            id: "metadata-example",
            object: "chat.completion",
            model,
            choices: [
                {
                    index: 0,
                    message: { role: "assistant", content: JSON.stringify(agent) },
                    finish_reason: "stop",
                },
            ],
        })
    );
});
const held = once(server, "metadata-held");
const home = await mkdtemp(resolve(".copilot-agent-metadata-example-"));
let client;
try {
    server.listen(0, "127.0.0.1");
    await once(server, "listening");
    const address = server.address();
    assert.ok(address && typeof address !== "string");
    client = new CopilotClient({
        mode: "coding-agent",
        runtime: RuntimeConnection.forSpawnedStdio({
            path: resolve(runtimePath),
            env: { ...process.env, COPILOT_HOME: home },
            workingDirectory: home,
        }),
        github: { useLoggedInUser: false },
    });
    await client.start();
    const session = await client.createSession({
        configDirectory: home,
        workingDirectory: home,
        enableConfigDiscovery: false,
        extensions: { enabled: false },
        github: { capi: { enabled: false } },
        model,
        inference: {
            defaultProvider: "local-example",
            providers: [
                {
                    name: "local-example",
                    type: "openai",
                    wireApi: "completions",
                    baseUrl: `http://127.0.0.1:${address.port}/v1`,
                    apiKey: "local-example-only",
                },
            ],
            models: [{ id: model, modelId: model, provider: "local-example" }],
        },
    });
    try {
        const internalSession = /** @type {typeof session & {
            readonly internalRpc: Pick<
                ReturnType<typeof import("../src/generated/rpc.js").createInternalSessionRpc>,
                "agent"
            >
        }} */ (session);
        const generation = await internalSession.internalRpc.agent.startMetadataGeneration({
            description: "Create an agent that reviews public boundaries.",
            availableModels: [],
        });
        const result = await internalSession.internalRpc.agent.getMetadataGenerationResult(generation);
        assert.deepEqual(result, { kind: "success", agent });
        console.log("Generated metadata:", JSON.stringify(result));

        const cancelled = await internalSession.internalRpc.agent.startMetadataGeneration({
            description: "Cancel this metadata attempt after the provider receives it.",
            availableModels: [],
        });
        await held;
        await internalSession.internalRpc.agent.cancelMetadataGeneration(cancelled);
        console.log("Cancelled transmitted attempt:", cancelled.generationId);
    } finally {
        await session.disconnect();
    }
} finally {
    try {
        await client?.stop();
    } finally {
        server.closeAllConnections();
        if (server.listening) await new Promise((resolve) => server.close(resolve));
        await rm(home, { recursive: true, force: true });
    }
}
