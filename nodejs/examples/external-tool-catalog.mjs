/* Copyright (c) Microsoft Corporation. All rights reserved. */

// Run with the matching checkout's runtime: node src/sdk/nodejs/examples/external-tool-catalog.mjs /path/to/copilot-runtime
import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { join, resolve } from "node:path";
import { approveAll, CopilotClient, defineTool, RuntimeConnection } from "@microsoft/copilot-sdk";

const runtimePath = process.argv[2];
if (!runtimePath) {
    throw new Error("Usage: node external-tool-catalog.mjs <same-checkout copilot-runtime path>");
}
const home = await mkdtemp(resolve(".copilot-tool-catalog-example-"));
const client = new CopilotClient({
    mode: "coding-agent",
    runtime: RuntimeConnection.forSpawnedStdio({
        path: resolve(runtimePath),
        env: { ...process.env, COPILOT_HOME: join(home, "profile") },
    }),
    github: { useLoggedInUser: false },
});
try {
    const session = await client.createSession({
        workingDirectory: home,
        model: "example/example-model",
        inference: {
            providers: [
                {
                    name: "example",
                    type: "openai",
                    baseUrl: "http://127.0.0.1:1",
                    apiKey: "example",
                },
            ],
            models: [{ provider: "example", id: "example-model" }],
        },
        github: { capi: { enabled: false } },
        permissions: { onRequest: approveAll },
        extensions: { enabled: false },
        tools: {
            definitions: [
                defineTool("original_lookup", {
                    description: "The original lookup.",
                    parameters: {
                        type: "object",
                        properties: { key: { type: "string" } },
                        required: ["key"],
                    },
                    metadata: { "example/catalog": true },
                    handler: () => "original",
                }),
            ],
        },
    });
    await session.rpc.tools.initializeAndValidate();
    const originalTools = (await session.rpc.tools.getCurrentMetadata()).tools;
    assert.ok(originalTools);
    const original = originalTools.find((tool) => tool.name === "original_lookup");
    assert.deepEqual(original?.input_schema, {
        type: "object",
        properties: { key: { type: "string" } },
        required: ["key"],
    });
    await session.setTools([
        defineTool("replacement_lookup", {
            description: "The replacement lookup.",
            handler: () => "replacement",
        }),
    ]);
    await session.rpc.tools.initializeAndValidate();
    const tools = (await session.rpc.tools.getCurrentMetadata()).tools;
    assert.ok(tools?.some((tool) => tool.name === "replacement_lookup"));
    assert.ok(!tools?.some((tool) => tool.name === "original_lookup"));
    console.log(
        JSON.stringify({ schemaPreserved: true, replacementPresent: true, originalRemoved: true })
    );
} finally {
    try {
        const errors = await client.stop();
        if (errors.length > 0) {
            throw new AggregateError(errors, "Failed to stop the Copilot client");
        }
    } finally {
        await rm(home, { recursive: true, force: true });
    }
}
