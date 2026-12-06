/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

// Run with COPILOT_CLI_PATH set to this checkout's built runtime.
import assert from "node:assert/strict";
import { once } from "node:events";
import { mkdir } from "node:fs/promises";
import { createServer } from "node:http";
import { resolve } from "node:path";
import { CopilotClient, defineTool, RuntimeConnection } from "@microsoft/copilot-sdk";

const directory = process.argv[2];
if (!directory) {
    throw new Error(
        "Usage: tsx examples/internal-system-message-context.ts <private-state-directory>"
    );
}
const baseDirectory = resolve(directory);
await mkdir(baseDirectory, { recursive: true });
const system = "You are a helpful assistant. Preserve this exact system context.";
const requests: Array<{
    messages: Array<{ role: string; content: unknown }>;
    tools?: Array<{
        type: string;
        function: { name: string; description?: string; parameters: unknown };
    }>;
}> = [];
const server = createServer(async (request, response) => {
    try {
        assert.equal(request.url, "/v1/chat/completions");
        const chunks: Buffer[] = [];
        for await (const chunk of request) chunks.push(Buffer.from(chunk));
        requests.push(JSON.parse(Buffer.concat(chunks).toString("utf8")));
        response.writeHead(200, { "Content-Type": "application/json" });
        response.end(
            JSON.stringify({
                id: `context-example-${requests.length}`,
                object: "chat.completion",
                created: 0,
                model: "gpt-4o",
                choices: [
                    {
                        index: 0,
                        message: { role: "assistant", content: "CONTEXT_OK" },
                        finish_reason: "stop",
                    },
                ],
                usage: { prompt_tokens: 10, completion_tokens: 2, total_tokens: 12 },
            })
        );
    } catch {
        response.writeHead(500, { "Content-Type": "text/plain; charset=utf-8" });
        response.end("Invalid example provider request.");
    }
});
server.listen(0, "127.0.0.1");
await once(server, "listening");
try {
    const address = server.address();
    assert(address && typeof address !== "string");
    await using client = new CopilotClient({
        mode: "coding-agent",
        runtime: RuntimeConnection.forInProcess({ baseDirectory }),
        github: { token: "", useLoggedInUser: false },
    });
    let toolInvocations = 0;
    const tool = defineTool("context_example_ping", {
        description: "Return a fixed example response.",
        parameters: { type: "object", properties: {}, additionalProperties: false },
        defer: "never",
        handler: () => {
            toolInvocations++;
            return "pong";
        },
    });
    await using session = await client.createSession({
        enableConfigDiscovery: false,
        workingDirectory: baseDirectory,
        configDirectory: baseDirectory,
        model: "gpt-4o",
        github: { capi: { enabled: false } },
        extensions: { enabled: false },
        events: { streaming: false },
        mcp: { servers: {} },
        tools: { availableTools: [tool.name], definitions: [tool] },
        inference: {
            defaultProvider: "local-example",
            providers: [
                {
                    name: "local-example",
                    type: "openai",
                    wireApi: "completions",
                    baseUrl: `http://127.0.0.1:${address.port}/v1`,
                    apiKey: "local-example-key",
                },
            ],
            models: [{ id: "gpt-4o", provider: "local-example", modelId: "gpt-4o" }],
        },
        systemMessage: { mode: "replace", content: system },
    });
    const prompts = ["First context example", "Second context example"];
    for (const prompt of prompts) {
        assert.equal((await session.sendAndWait({ prompt }))?.data.content, "CONTEXT_OK");
    }
    assert.equal(requests.length, 2);
    for (const [index, request] of requests.entries()) {
        assert.deepEqual(
            request.messages.map((message) => message.role),
            index === 0 ? ["system", "user"] : ["system", "user", "assistant", "user"]
        );
        assert.deepEqual(
            request.messages.filter((message) => message.role === "system"),
            [{ role: "system", content: system }]
        );
        assert(request.tools, "The model request must include the configured SDK tool.");
        assert.equal(request.tools.length, 1);
        assert.equal(request.tools[0].type, "function");
        assert.equal(request.tools[0].function.name, tool.name);
        assert.equal(request.tools[0].function.description, tool.description);
        assert.deepEqual(request.tools[0].function.parameters, tool.parameters);
        assert.deepEqual(
            request.messages
                .filter((message) => message.role === "user")
                .map((message) => {
                    assert(typeof message.content === "string");
                    // The runtime adds a current timestamp before each user prompt.
                    return message.content.replace(
                        /^<current_datetime>[^<]+<\/current_datetime>\n\n/,
                        ""
                    );
                }),
            prompts.slice(0, index + 1)
        );
        assert.deepEqual(
            request.messages.filter((message) => message.role === "assistant"),
            index === 0 ? [] : [{ role: "assistant", content: "CONTEXT_OK" }]
        );
    }
    assert.deepEqual(
        requests[1].messages.slice(0, requests[0].messages.length),
        requests[0].messages
    );
    assert.equal(JSON.stringify(requests[1].tools), JSON.stringify(requests[0].tools));
    assert.equal(toolInvocations, 0);
    console.log(
        JSON.stringify({
            system: requests[0].messages[0],
            tool: requests[0].tools?.[0],
            toolInvocations,
            turns: requests.length,
        })
    );
} finally {
    server.closeAllConnections();
    await new Promise<void>((resolve, reject) =>
        server.close((error) => (error ? reject(error) : resolve()))
    );
}
