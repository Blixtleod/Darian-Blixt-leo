/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { join, resolve } from "node:path";
import { CopilotClient, defineTool, RuntimeConnection } from "../src/index.js";

const runtimePath = process.argv[2];
const providerUrl = process.argv[3];
if (!runtimePath || !providerUrl) {
    throw new Error(
        "Usage: tsx examples/tool-search-config.ts <same-checkout copilot-runtime path> <OpenAI-compatible provider URL>"
    );
}

const home = await mkdtemp(resolve(".copilot-tool-search-example-"));
const client = new CopilotClient({
    mode: "coding-agent",
    runtime: RuntimeConnection.forSpawnedStdio({
        path: resolve(runtimePath),
        env: {
            ...process.env,
            COPILOT_HOME: join(home, "profile"),
            TOOL_SEARCH_DISABLED: "false",
            TOOL_SEARCH_BUILTIN_ANTHROPIC: "false",
            COPILOT_EXP_COPILOT_CLI_TOOL_SEARCH_BUILTIN_ANTHROPIC: "false",
        },
    }),
    github: { useLoggedInUser: false },
});

try {
    const search = { enabled: true, deferThreshold: 0 };
    const session = await client.createSession({
        workingDirectory: home,
        configDirectory: join(home, "profile"),
        enableConfigDiscovery: false,
        model: "claude-sonnet-4.6",
        inference: {
            defaultProvider: "example",
            providers: [
                {
                    name: "example",
                    type: "openai",
                    baseUrl: providerUrl,
                    apiKey: "example",
                },
            ],
            models: [{ provider: "example", id: "claude-sonnet-4.6" }],
        },
        github: { capi: { enabled: false } },
        extensions: { enabled: false },
        tools: {
            search,
            definitions: [
                defineTool("example_lookup", {
                    description: "An example tool that search can discover.",
                    handler: () => "example",
                }),
            ],
        },
    });
    await session.rpc.tools.initializeAndValidate();
    await session.sendAndWait({ prompt: "Reply with TOOL_SEARCH_EXAMPLE_DONE." });
    const tools = (await session.rpc.tools.getCurrentMetadata()).tools ?? [];
    const deferred = tools.find((tool) => tool.name === "example_lookup")?.deferLoading;
    assert.equal(deferred, true);
    assert.deepEqual(search, { enabled: true, deferThreshold: 0 });
    console.log(JSON.stringify({ deferred, search }));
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
