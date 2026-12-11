/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import assert from "node:assert/strict";
import { inspect } from "node:util";
// Repository-only example: run with node --import tsx.
import { approveAll, CopilotClient } from "../src/index.js";

const runtimePath = process.argv[2];
if (!runtimePath) {
    throw new Error("Usage: node examples/agent-file-authoring.mjs <runtime-path> [project-path]");
}
const client = new CopilotClient({
    mode: "coding-agent",
    runtime: { kind: "spawned-stdio", path: runtimePath },
    github: { useLoggedInUser: false },
});
try {
    await client.start();
    const agents = client.rpc.agents;
    const internalAgents = client["internalRpc"].agents;
    const request = Object.freeze({
        name: "Code reviewer",
        description: "Reviews code without edits",
        tools: ["read", "search"],
        instructions: "Check the proposed change.",
    });
    assert.equal((await agents.validateName({ name: request.name })).valid, true);
    const { categories } = await agents.listToolCategories();
    const { content } = await agents.generateFileContent(request);
    assert.ok(content.includes("tools: ['read', 'search']"));
    const parsed = await internalAgents.parseMarkdown({
        markdown: content.replace(
            "\n---\n",
            [
                "",
                "extra-field: ignored",
                "github: { toolsets: [repos], revision: 9007199254740993 }",
                "mcp-servers:",
                "  local: { command: review-tools, args: [], tools: ['*'], revision: 9007199254740993 }",
                "hooks:",
                "  PostToolUse:",
                "    - type: command",
                "      command: echo reviewed",
                "---",
                "",
            ].join("\n")
        ),
    });
    if (parsed.kind !== "success") {
        throw new Error(parsed.message);
    }
    assert.deepEqual(parsed.warnings, ["unknown field ignored: extra-field"]);
    assert.deepEqual(parsed.agent.github, {
        toolsets: ["repos"],
        revision: 9007199254740993n,
    });
    assert.ok(parsed.agent.hooks?.postToolUse);
    const local = parsed.agent.mcpServers?.local;
    if (
        !local ||
        typeof local !== "object" ||
        Array.isArray(local) ||
        typeof local.command !== "string"
    ) {
        throw new Error("Missing parsed local MCP server command.");
    }
    assert.equal(local.revision, 9007199254740993n);
    const options = {
        permissions: { onRequest: approveAll },
        enableConfigDiscovery: false,
        agents: {
            definitions: [
                {
                    name: parsed.agent.name ?? "reviewer",
                    prompt: parsed.agent.prompt,
                    mcpServers: { local: { ...local, command: local.command } },
                },
            ],
        },
    };
    const session = await client.createSession(options);
    const resumed = await client.resumeSession(session.sessionId, options);
    const configured = (await resumed.rpc.agent.list()).agents.find(
        ({ name }) => name === options.agents.definitions[0].name
    );
    assert.ok(configured);
    const invalid = await internalAgents.parseMarkdown({
        markdown: "---\nname: 42\ndescription: Reviews code\n---\nBody",
    });
    assert.equal(invalid.kind, "error", JSON.stringify(invalid));
    let created;
    if (process.argv[3]) {
        created = await agents.createFile({
            name: request.name,
            description: request.description,
            instructions: request.instructions,
            enabledCategories: ["read"],
            location: "project",
            projectPath: process.argv[3],
            userConfigDir: process.argv[3],
        });
        assert.equal(created.kind, "success", JSON.stringify(created));
    }
    console.log(
        inspect(
            {
                categories: categories.map(({ id }) => id),
                content,
                parsed,
                configured: { name: configured.name, exactAuthoredRevision: local.revision },
                invalid,
                created,
            },
            { depth: null, colors: false }
        )
    );
} finally {
    await client.stop();
}
