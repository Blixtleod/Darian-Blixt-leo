/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import { pathToFileURL } from "node:url";
import { CopilotClient, RuntimeConnection } from "../src/index.js";
import type {
    McpComputerUseApplyConfigurationRequest,
    McpComputerUseApplyConfigurationResult,
} from "../src/generated/rpc.js";

/** Preview the built-in overlay without starting the MCP server. */
export async function previewComputerUseConfiguration(
    client: CopilotClient
): Promise<McpComputerUseApplyConfigurationResult> {
    return client["internalRpc"].mcp.computerUse.applyConfiguration({
        servers: {
            "computer-use": {
                command: "computer-use",
                args: ["--example"],
                source: "builtin",
                sourcePath: "/example/builtin/mcp.json",
                env: { EXAMPLE: "kept" },
                customField: { keep: true },
            },
        },
        disabledServers: ["unrelated", "unrelated"],
        enabledServers: ["computer-use"],
    } satisfies McpComputerUseApplyConfigurationRequest);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
    const directory = process.argv[2];
    if (!directory) {
        throw new Error(
            "Usage: tsx examples/computer-use-mcp-config.ts <isolated-config-directory> [runtime-path]"
        );
    }
    const client = new CopilotClient({
        mode: "coding-agent",
        runtime: RuntimeConnection.forSpawnedStdio({
            path: process.argv[3] ?? process.env.COPILOT_CLI_PATH,
            baseDirectory: directory,
            env: {
                COPILOT_COMPUTER_USE_EXAMPLE: "example-value",
            },
        }),
    });
    try {
        await client.start();
        console.log(JSON.stringify(await previewComputerUseConfiguration(client), null, 2));
    } finally {
        const errors = await client.stop();
        if (errors.length)
            throw new AggregateError(errors, "The example runtime did not stop cleanly");
    }
}
